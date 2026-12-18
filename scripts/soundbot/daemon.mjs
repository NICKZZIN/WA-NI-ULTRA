/**
 * WA-NI-ULTRA Embedded Sticker & Sound-Sticker Engine (Node.js + @whiskeysockets/baileys 7).
 *
 * Features:
 * - Supports BOTH `/send-sticker` (`/fig` & `/s`: static images, silent videos, GIFs, albums)
 *   AND `/send-sound-sticker` (`/figsom` & `/ss`: 134 -> 1 -> 26 -> 26 wrapper + HKDFv3 streamingSidecar)
 * - Indestructible Multi-Mirror Session Persistence (`sessao` + `sessao_mirror` + external `Documents`/`Download`
 *   backups + `makeCacheableSignalKeyStore` + persisted `wa_version.json`) — survives phone reboots,
 *   APK updates, Wi-Fi drops, `440 connectionReplaced`, `515 restartRequired`, and offline boots!
 * - On-Demand Hibernation (`AUTO_EXIT_ON_IDLE=1`): wakes only when a command is used in chat, sends the
 *   sticker(s), and cleanly flushes & hibernates after 90s of inactivity (`0%` idle battery & `0 MB` RAM).
 */
import http from 'node:http';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createCipheriv, createHash, createHmac, timingSafeEqual } from 'node:crypto';
import makeWASocket, {
  Browsers,
  BufferJSON,
  DisconnectReason,
  downloadMediaMessage,
  encryptedStream,
  encodeWAMessage,
  fetchLatestBaileysVersion,
  generateWAMessageFromContent,
  getMediaKeys,
  initAuthCreds,
  jidNormalizedUser,
  makeCacheableSignalKeyStore,
  prepareWAMessageMedia,
  proto,
} from '@whiskeysockets/baileys';
import pino from 'pino';

// Override Termux Node's hardcoded '/data/data/com.termux/files/usr/tmp' fallback in os.tmpdir()
const RESOLVED_DATA_DIR = path.resolve(process.env.BOT_DATA_DIR || './soundbot_data');
const SAFE_TMP_DIR = path.join(RESOLVED_DATA_DIR, 'tmp');
try { fs.mkdirSync(SAFE_TMP_DIR, { recursive: true }); } catch {}
process.env.TMPDIR = SAFE_TMP_DIR;
process.env.TMP = SAFE_TMP_DIR;
process.env.TEMP = SAFE_TMP_DIR;
const patchedTmpdir = () => {
  try { fs.mkdirSync(SAFE_TMP_DIR, { recursive: true }); } catch {}
  return SAFE_TMP_DIR;
};
patchedTmpdir[Symbol.toPrimitive] = () => patchedTmpdir();
os.tmpdir = patchedTmpdir;

export { proto, encodeWAMessage, encryptedStream, lookupSentMessageForRetry };

const FIELD_STICKER = 26;
const FIELD_STICKER_AUDIO = 26;
const FIELD_SOUND_WRAPPER = 134;
const FIELD_FUTURE_PROOF_MESSAGE = 1;
const SIDECAR_CHUNK = 64 * 1024;
const FALLBACK_WA_VERSION = [2, 3000, 1035194821];
const IDLE_HIBERNATE_MS = Number(process.env.BOT_IDLE_MS || 120_000);
const AUTO_EXIT_ON_IDLE = process.env.AUTO_EXIT_ON_IDLE === '1';

export const SOUND_STICKER_BYTES = Symbol.for('wa-ni-ultra.sound-sticker.wrapper');

function varint(value) {
  const bytes = [];
  do {
    let byte = value % 128;
    value = Math.floor(value / 128);
    if (value) byte |= 0x80;
    bytes.push(byte);
  } while (value);
  return Buffer.from(bytes);
}

function lengthField(field, payload) {
  return Buffer.concat([varint(field * 8 + 2), varint(payload.length), payload]);
}

export function buildSoundStickerWrapper(sticker, audio) {
  const stickerBytes = Buffer.concat([
    proto.Message.StickerMessage.encode(sticker).finish(),
    lengthField(FIELD_STICKER_AUDIO, proto.Message.AudioMessage.encode(audio).finish()),
  ]);
  const innerMessage = lengthField(FIELD_STICKER, stickerBytes);
  return lengthField(FIELD_FUTURE_PROOF_MESSAGE, innerMessage);
}

let encoderInstalled = false;
export function installSoundStickerEncoder() {
  if (encoderInstalled) return;
  const original = proto.Message.encode;
  const patched = function encode(message, writer) {
    const wrapper = message?.[SOUND_STICKER_BYTES];
    if (!wrapper) return original.call(proto.Message, message, writer);
    const { stickerMessage: _visibleOnlyToBaileys, ...rest } = message;
    const out = original.call(proto.Message, rest, writer);
    out.uint32(FIELD_SOUND_WRAPPER * 8 + 2).bytes(wrapper);
    return out;
  };
  proto.Message.encode = patched;
  encoderInstalled = true;
}

export async function createStreamingSidecar(audio, mediaKey, fileEncSha256) {
  const { iv, cipherKey, macKey } = await getMediaKeys(Buffer.from(mediaKey), 'audio');
  if (!iv || !cipherKey || !macKey) {
    throw new Error('Falha ao derivar chaves de criptografia do áudio.');
  }
  const cipher = createCipheriv('aes-256-cbc', cipherKey, iv);
  const encrypted = Buffer.concat([cipher.update(audio), cipher.final()]);
  const mac = createHmac('sha256', macKey).update(iv).update(encrypted).digest().subarray(0, 10);
  const hash = createHash('sha256').update(encrypted).update(mac).digest();
  if (hash.length !== fileEncSha256.length || !timingSafeEqual(hash, Buffer.from(fileEncSha256))) {
    throw new Error('Hash do áudio cifrado diverge do upload MMS.');
  }
  const parts = [];
  for (let start = 0; start < encrypted.length; start += SIDECAR_CHUNK) {
    const previous = start === 0 ? iv : encrypted.subarray(start - 16, start);
    const chunk = encrypted.subarray(start, start + SIDECAR_CHUNK);
    parts.push(createHmac('sha256', macKey).update(previous).update(chunk).digest().subarray(0, 10));
  }
  return Buffer.concat(parts);
}

export function oggOpusSeconds(ogg) {
  const head = ogg.indexOf(Buffer.from('OpusHead'));
  const preSkip = head >= 0 && head + 12 <= ogg.length ? ogg.readUInt16LE(head + 10) : 0;
  const last = ogg.lastIndexOf(Buffer.from('OggS'));
  if (last < 0 || last + 14 > ogg.length) return 0;
  const granule = Number(ogg.readBigInt64LE(last + 6));
  return Math.max(0, (granule - preSkip) / 48000);
}

function makeChunk(type, payload) {
  const header = Buffer.alloc(8);
  header.write(type, 0, 'ascii');
  header.writeUInt32LE(payload.length, 4);
  return Buffer.concat([header, payload, payload.length % 2 ? Buffer.alloc(1) : Buffer.alloc(0)]);
}

export function inspectWebp(data) {
  if (data.length < 20 || data.toString('ascii', 0, 4) !== 'RIFF' || data.toString('ascii', 8, 12) !== 'WEBP') {
    throw new Error('Arquivo WebP inválido.');
  }
  let offset = 12, width = 512, height = 512, animated = false, frames = 0, durationMs = 0;
  while (offset + 8 <= data.length) {
    const type = data.toString('ascii', offset, offset + 4);
    const size = data.readUInt32LE(offset + 4);
    const body = offset + 8;
    if (body + size > data.length) break;
    if (type === 'VP8X') {
      animated = (data[body] & 0x02) !== 0;
      width = data.readUIntLE(body + 4, 3) + 1;
      height = data.readUIntLE(body + 7, 3) + 1;
    } else if (type === 'ANMF') {
      frames++;
      durationMs += data.readUIntLE(body + 12, 3);
    } else if ((type === 'VP8 ' || type === 'VP8L') && frames === 0 && !animated) {
      if (type === 'VP8L') {
        const bits = data.readUInt32LE(body + 1);
        width = (bits & 0x3fff) + 1;
        height = ((bits >> 14) & 0x3fff) + 1;
      } else {
        width = data.readUInt16LE(body + 6) & 0x3fff;
        height = data.readUInt16LE(body + 8) & 0x3fff;
      }
      frames = 1;
    }
    offset = body + size + (size % 2);
  }
  if (!animated && !frames) frames = 1;
  return { width, height, animated, frames, durationMs };
}

function makePackId(packName, author) {
  const h = createHash('sha256').update(`wa-ni-ultra|${packName}|${author}`).digest('hex');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20, 32)}`;
}

function injectExifMetaIntoWebp(webp, metaObj) {
  const info = inspectWebp(webp);
  const json = Buffer.from(JSON.stringify(metaObj), 'utf8');
  const tiff = Buffer.from([
    0x49, 0x49, 0x2a, 0x00, 0x08, 0x00, 0x00, 0x00, 0x01, 0x00,
    0x41, 0x57, 0x07, 0x00, 0x00, 0x00, 0x00, 0x00, 0x16, 0x00, 0x00, 0x00,
  ]);
  tiff.writeUInt32LE(json.length, 14);
  const exifChunk = makeChunk('EXIF', Buffer.concat([tiff, json]));

  const chunks = [];
  let offset = 12, hasVp8x = false, hasAlpha = false;
  while (offset + 8 <= webp.length) {
    const type = webp.toString('ascii', offset, offset + 4);
    const size = webp.readUInt32LE(offset + 4);
    const end = offset + 8 + size + (size % 2);
    if (end > webp.length) break;
    if (type === 'ALPH' || type === 'VP8L') hasAlpha = true;
    if (type !== 'EXIF') chunks.push(Buffer.from(webp.subarray(offset, end)));
    if (type === 'VP8X') hasVp8x = true;
    offset = end;
  }
  if (!hasVp8x) {
    const vp8x = Buffer.alloc(10);
    vp8x[0] = (hasAlpha ? 0x10 : 0) | (info.animated ? 0x02 : 0);
    vp8x.writeUIntLE(Math.max(1, info.width) - 1, 4, 3);
    vp8x.writeUIntLE(Math.max(1, info.height) - 1, 7, 3);
    chunks.unshift(makeChunk('VP8X', vp8x));
  }
  chunks[0][8] = chunks[0][8] | 0x08;
  const body = Buffer.concat([Buffer.from('WEBP', 'ascii'), ...chunks, exifChunk]);
  const riff = Buffer.alloc(8);
  riff.write('RIFF', 0, 'ascii');
  riff.writeUInt32LE(body.length, 4);
  return Buffer.concat([riff, body]);
}

export function tagPlainStickerWebp(webp, { packName = 'WA-NI-ULTRA', author = '@NickC137' } = {}) {
  return injectExifMetaIntoWebp(webp, {
    'sticker-pack-id': makePackId(packName, author),
    'sticker-pack-name': packName || 'WA-NI-ULTRA',
    'sticker-pack-publisher': author || '@NickC137',
    emojis: ['✨'],
  });
}

export function tagSoundStickerWebp(webp, ogg, { packName = 'WA-NI-ULTRA', author = '@NickC137' } = {}) {
  const soundSha = createHash('sha256').update(ogg).digest('base64');
  return injectExifMetaIntoWebp(webp, {
    'sticker-pack-id': makePackId(packName, author),
    'sticker-pack-name': packName || 'WA-NI-ULTRA',
    'sticker-pack-publisher': author || '@NickC137',
    emojis: ['🔊'],
    'sound-sha256': soundSha,
  });
}

const sentRetryMemory = new Map();
const groupMetadataMemory = new Map();
const SENT_RETRY_CACHE_FILE = path.join(RESOLVED_DATA_DIR, 'sent_retry_cache.json');
let sentRetryDiskLoaded = false;

function serializeOutgoingMessageForDisk(content) {
  if (!content || typeof content !== 'object') return null;
  const wrapper = content[SOUND_STICKER_BYTES];
  const plainObj = typeof proto.Message.toObject === 'function'
    ? proto.Message.toObject(proto.Message.fromObject(content), { defaults: false })
    : { ...content };
  return {
    messageObj: plainObj,
    soundWrapperB64: Buffer.isBuffer(wrapper) ? wrapper.toString('base64') : null,
    ts: Date.now(),
  };
}

function deserializeOutgoingMessageFromDisk(entry) {
  if (!entry?.messageObj) return undefined;
  const restored = proto.Message.fromObject(entry.messageObj);
  if (entry.soundWrapperB64) {
    restored[SOUND_STICKER_BYTES] = Buffer.from(entry.soundWrapperB64, 'base64');
  }
  return restored;
}

async function ensureSentRetryDiskLoaded() {
  if (sentRetryDiskLoaded) return;
  sentRetryDiskLoaded = true;
  try {
    const raw = await fsp.readFile(SENT_RETRY_CACHE_FILE, 'utf8');
    if (!raw || !raw.trim()) return;
    const parsed = JSON.parse(raw, BufferJSON.reviver);
    if (!parsed || typeof parsed !== 'object') return;
    const cutoff = Date.now() - 24 * 60 * 60 * 1000;
    for (const [msgId, entry] of Object.entries(parsed)) {
      if (!msgId || !entry || (entry.ts && entry.ts < cutoff)) continue;
      if (!sentRetryMemory.has(msgId)) {
        const msg = deserializeOutgoingMessageFromDisk(entry);
        if (msg) {
          sentRetryMemory.set(msgId, { msg, diskEntry: entry });
        }
      }
    }
  } catch {}
}

function recordSentMessageForRetry(msgId, content) {
  if (!msgId || !content) return;
  const diskEntry = serializeOutgoingMessageForDisk(content);
  sentRetryMemory.set(msgId, { msg: content, diskEntry });
  while (sentRetryMemory.size > 240) {
    const oldest = sentRetryMemory.keys().next().value;
    sentRetryMemory.delete(oldest);
  }
  if (diskEntry) {
    enqueueFileOp(SENT_RETRY_CACHE_FILE, async () => {
      await ensureSentRetryDiskLoaded();
      const snapshot = {};
      const entries = Array.from(sentRetryMemory.entries()).slice(-80);
      for (const [id, val] of entries) {
        if (val?.diskEntry) snapshot[id] = val.diskEntry;
      }
      await atomicWriteFileSyncDisk(
        SENT_RETRY_CACHE_FILE,
        JSON.stringify(snapshot, BufferJSON.replacer)
      ).catch(() => {});
    });
  }
}

async function lookupSentMessageForRetry(key) {
  touchActivity();
  const id = key?.id;
  if (!id) return undefined;
  await ensureSentRetryDiskLoaded();
  const hit = sentRetryMemory.get(id);
  if (hit?.msg) {
    installSoundStickerEncoder();
    return hit.msg;
  }
  return undefined;
}

/**
 * Sends a plain WhatsApp sticker (`/fig` or `/s` — static image, silent video, or GIF)
 * via Baileys with official EXIF pack/author metadata and proper `isAnimated` flag.
 */
export async function sendPlainSticker(socket, jid, input) {
  if (!socket?.user?.id) throw new Error('Motor do bot ainda não está conectado ao WhatsApp.');
  const info = inspectWebp(input.sticker);
  const isAnimated = input.isAnimated !== undefined ? Boolean(input.isAnimated) : info.animated;
  const taggedSticker = tagPlainStickerWebp(input.sticker, {
    packName: input.packName,
    author: input.author,
  });

  if (typeof socket.waUploadToServer === 'function' && typeof socket.relayMessage === 'function') {
    const options = { upload: socket.waUploadToServer, mediaUploadTimeoutMs: 60_000 };
    const visual = await prepareWAMessageMedia(
      { sticker: taggedSticker, isAnimated, width: info.width || 512, height: info.height || 512 },
      options
    );
    if (!visual?.stickerMessage) {
      throw new Error('Falha ao fazer upload da figurinha WebP no WhatsApp.');
    }
    visual.stickerMessage.isAnimated = isAnimated;

    const message = generateWAMessageFromContent(jid, visual, {
      userJid: socket.user.id,
      quoted: input.quoted,
    });
    const content = message.message;
    if (!content?.stickerMessage || !message.key.id) {
      throw new Error('Falha ao construir pacote E2E da figurinha.');
    }
    content.stickerMessage.isAnimated = isAnimated;
    recordSentMessageForRetry(message.key.id, content);

    await socket.relayMessage(jid, content, { messageId: message.key.id });
    return message.key.id;
  }

  if (typeof socket.sendMessage === 'function') {
    const sent = await socket.sendMessage(
      jid,
      {
        sticker: taggedSticker,
        isAnimated,
        width: info.width || 512,
        height: info.height || 512,
      },
      input.quoted ? { quoted: input.quoted } : {}
    );
    if (sent?.key?.id && sent?.message) {
      recordSentMessageForRetry(sent.key.id, sent.message);
    }
    return sent?.key?.id || '';
  }

  throw new Error('Socket inválido para envio da figurinha.');
}

export async function sendSoundSticker(socket, jid, input) {
  if (!socket?.user?.id) throw new Error('Motor do bot ainda não está conectado ao WhatsApp.');
  const info = inspectWebp(input.sticker);
  const isAnimated = input.isAnimated !== undefined ? Boolean(input.isAnimated) : info.animated;
  const oggSecs = oggOpusSeconds(input.audio);
  const rawSec = oggSecs > 0.1 ? oggSecs : ((input.durationMs || 1000) / 1000);
  const seconds = Math.max(1, Math.ceil(rawSec));

  const taggedSticker = tagSoundStickerWebp(input.sticker, input.audio, {
    packName: input.packName,
    author: input.author,
  });

  const options = { upload: socket.waUploadToServer, mediaUploadTimeoutMs: 60_000 };
  const visual = await prepareWAMessageMedia(
    { sticker: taggedSticker, isAnimated, width: info.width || 512, height: info.height || 512 },
    options
  );
  const sound = await prepareWAMessageMedia(
    { audio: input.audio, mimetype: 'audio/ogg; codecs=opus', seconds },
    options
  );
  const audioMessage = sound.audioMessage;
  if (!visual.stickerMessage || !audioMessage?.mediaKey || !audioMessage.fileEncSha256) {
    throw new Error('Falha ao fazer upload do WebP/Opus no servidor do WhatsApp.');
  }
  audioMessage.streamingSidecar = await createStreamingSidecar(
    input.audio,
    audioMessage.mediaKey,
    audioMessage.fileEncSha256
  );

  const message = generateWAMessageFromContent(jid, visual, {
    userJid: socket.user.id,
    quoted: input.quoted,
  });
  const content = message.message;
  if (!content?.stickerMessage || !message.key.id) {
    throw new Error('Falha ao construir pacote E2E da figurinha sonora.');
  }
  content.stickerMessage.isAnimated = isAnimated;
  content[SOUND_STICKER_BYTES] = buildSoundStickerWrapper(content.stickerMessage, audioMessage);
  recordSentMessageForRetry(message.key.id, content);

  installSoundStickerEncoder();
  await socket.relayMessage(jid, content, { messageId: message.key.id });
  return message.key.id;
}

// ---------------------------------------------------------------------------
// Indestructible Multi-Mirror Auth State & On-Demand Localhost Control Server
// ---------------------------------------------------------------------------

const DATA_DIR = RESOLVED_DATA_DIR;
const AUTH_DIR = path.join(DATA_DIR, 'sessao');
const MIRROR_AUTH_DIR = path.join(DATA_DIR, 'sessao_mirror');
const VERSION_CACHE_FILE = path.join(DATA_DIR, 'wa_version.json');
const PORT = Number(process.env.BOT_PORT || 39871);
const logger = pino({ level: 'silent' });

function resolveBackupDirs() {
  const out = [MIRROR_AUTH_DIR];
  try {
    const ptr = path.join(DATA_DIR, 'backup_path.txt');
    if (fs.existsSync(ptr)) {
      const lines = fs.readFileSync(ptr, 'utf8').split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
      for (const p of lines) {
        if (!out.includes(p)) out.push(p);
      }
    }
  } catch {}
  return out;
}

let tmpSeq = 0;
const fileWriteChains = new Map();

function enqueueFileOp(key, fn) {
  const prev = fileWriteChains.get(key) || Promise.resolve();
  const next = prev.then(fn, fn);
  fileWriteChains.set(key, next.catch(() => {}));
  return next;
}

async function atomicWriteFileSyncDisk(filePath, contentStr) {
  await fsp.mkdir(path.dirname(filePath), { recursive: true }).catch(() => {});
  const tmpPath = `${filePath}.${process.pid}.${++tmpSeq}.tmp`;
  const fh = await fsp.open(tmpPath, 'w', 0o600);
  try {
    await fh.writeFile(contentStr, 'utf8');
    await fh.sync();
  } finally {
    await fh.close();
  }
  await fsp.rename(tmpPath, filePath);
}

async function safeReadJson(filePath) {
  try {
    const raw = await fsp.readFile(filePath, 'utf8');
    if (!raw || !raw.trim()) return null;
    return JSON.parse(raw, BufferJSON.reviver);
  } catch {
    return null;
  }
}

function isPairedCreds(c) {
  return Boolean(c && c.account && c.me?.id && String(c.me.id).includes(':'));
}

export async function useCrashProofAuthState(folder, backupFolders = []) {
  const mirrors = Array.isArray(backupFolders) ? backupFolders.filter(Boolean) : (backupFolders ? [backupFolders] : []);
  await fsp.mkdir(folder, { recursive: true });
  for (const m of mirrors) {
    await fsp.mkdir(m, { recursive: true }).catch(() => {});
  }

  const fixFileName = (file) => String(file || '').replace(/\//g, '__').replace(/:/g, '-');

  let creds = await safeReadJson(path.join(folder, 'creds.json'));

  // Always prefer a paired creds backup over an unauthenticated/corrupted creds.json!
  if (!isPairedCreds(creds)) {
    const candidates = [
      path.join(folder, 'creds.json.bak'),
      ...mirrors.map((m) => path.join(m, 'creds.json')),
      ...mirrors.map((m) => path.join(m, 'creds.json.bak')),
    ];
    for (const candPath of candidates) {
      const fromCand = await safeReadJson(candPath);
      if (isPairedCreds(fromCand) || (!creds?.noiseKey && fromCand?.noiseKey)) {
        creds = fromCand;
        const donorDir = path.dirname(candPath);
        if (donorDir !== folder) {
          try {
            const files = await fsp.readdir(donorDir);
            for (const f of files) {
              if (f.endsWith('.json')) {
                const dest = path.join(folder, f);
                if (!fs.existsSync(dest)) {
                  await fsp.copyFile(path.join(donorDir, f), dest).catch(() => {});
                }
              }
            }
          } catch {}
        }
        await atomicWriteFileSyncDisk(
          path.join(folder, 'creds.json'),
          JSON.stringify(creds, BufferJSON.replacer)
        ).catch(() => {});
        if (isPairedCreds(creds)) break;
      }
    }
  }

  if (!creds) {
    creds = initAuthCreds();
  }

  if (isPairedCreds(creds)) {
    creds.registered = true;
  } else if (creds.me && !creds.account) {
    delete creds.me;
    delete creds.pairingCode;
    creds.registered = false;
  }

  const writeData = (data, file) => {
    const safeName = fixFileName(file);
    const primaryPath = path.join(folder, safeName);
    return enqueueFileOp(primaryPath, async () => {
      const serialized = JSON.stringify(data, BufferJSON.replacer);
      await atomicWriteFileSyncDisk(primaryPath, serialized);
      if (safeName === 'creds.json' && isPairedCreds(data)) {
        await atomicWriteFileSyncDisk(path.join(folder, 'creds.json.bak'), serialized).catch(() => {});
      }
      for (const m of mirrors) {
        await atomicWriteFileSyncDisk(path.join(m, safeName), serialized).catch(() => {});
        if (safeName === 'creds.json' && isPairedCreds(data)) {
          await atomicWriteFileSyncDisk(path.join(m, 'creds.json.bak'), serialized).catch(() => {});
        }
      }
    });
  };

  const readData = async (file) => {
    const safeName = fixFileName(file);
    let val = await safeReadJson(path.join(folder, safeName));
    if (val == null) {
      for (const m of mirrors) {
        val = await safeReadJson(path.join(m, safeName));
        if (val != null) break;
      }
    }
    return val;
  };

  const removeData = (file) => {
    const safeName = fixFileName(file);
    const primaryPath = path.join(folder, safeName);
    return enqueueFileOp(primaryPath, async () => {
      await fsp.unlink(primaryPath).catch(() => {});
      for (const m of mirrors) {
        await fsp.unlink(path.join(m, safeName)).catch(() => {});
      }
    });
  };

  const rawKeyStore = {
    get: async (type, ids) => {
      const out = {};
      await Promise.all(
        ids.map(async (id) => {
          let value = await readData(`${type}-${id}.json`);
          if (type === 'app-state-sync-key' && value) {
            value = proto.Message.AppStateSyncKeyData.fromObject(value);
          }
          out[id] = value;
        })
      );
      return out;
    },
    set: async (data) => {
      const tasks = [];
      for (const category in data) {
        for (const id in data[category]) {
          const value = data[category][id];
          const file = `${category}-${id}.json`;
          tasks.push(value ? writeData(value, file) : removeData(file));
        }
      }
      await Promise.all(tasks);
    },
  };

  return {
    state: {
      creds,
      keys: typeof makeCacheableSignalKeyStore === 'function'
        ? makeCacheableSignalKeyStore(rawKeyStore, logger)
        : rawKeyStore,
    },
    saveCreds: () => {
      if (isPairedCreds(creds)) {
        creds.registered = true;
      }
      return writeData(creds, 'creds.json');
    },
  };
}

let socket = null;
let connectionState = 'starting'; // starting | waiting_pair | connecting | connected | hibernating | logged_out
let savedUserJid = '';
let currentPairingCode = '';
let currentQr = '';
let lastError = '';
let reconnectAttempt = 0;
let consecutive401Count = 0;
let reconnectTimer = null;
let idleHibernateTimer = null;
let activeOpsCount = 0;
let cachedWaVersion = null;
let qrReadyWaiters = [];
let connectedWaiters = [];
let pendingSavePromise = Promise.resolve();
let connectInFlight = null;

const logRing = [];
function botLog(msg) {
  const line = `[${new Date().toLocaleTimeString('pt-BR')}] [BotEngine] ${msg}`;
  console.log(line);
  logRing.push(line);
  if (logRing.length > 120) logRing.shift();
}

const recentMessages = new Map();
function cacheMessage(msg) {
  const id = msg?.key?.id;
  if (!id) return;
  recentMessages.set(id, msg);
  if (recentMessages.size > 400) {
    const oldest = recentMessages.keys().next().value;
    recentMessages.delete(oldest);
  }
}

function notifyQrWaiters() {
  const waiters = qrReadyWaiters;
  qrReadyWaiters = [];
  for (const resolve of waiters) resolve();
}

function notifyConnectedWaiters(ok) {
  const waiters = connectedWaiters;
  connectedWaiters = [];
  for (const resolve of waiters) resolve(ok);
}

function touchActivity() {
  clearTimeout(idleHibernateTimer);
  if (IDLE_HIBERNATE_MS <= 0) return;
  idleHibernateTimer = setTimeout(() => {
    void maybeHibernateOnIdle();
  }, IDLE_HIBERNATE_MS);
}

async function maybeHibernateOnIdle() {
  if (activeOpsCount > 0 || connectionState === 'waiting_pair' || currentPairingCode) {
    touchActivity();
    return;
  }
  await Promise.allSettled([pendingSavePromise, ...fileWriteChains.values()]);
  if (socket) {
    const prev = socket;
    socket = null;
    try { prev.ev.removeAllListeners(); prev.end(undefined); } catch {}
  }
  clearTimeout(reconnectTimer);
  connectionState = 'hibernating';
  botLog('Sem comandos recentes — entrando em modo hibernação (0% bateria · sessão salva blindada).');
  if (AUTO_EXIT_ON_IDLE && process.env.BOT_TEST_MODE !== '1') {
    setTimeout(() => process.exit(0), 250);
  }
}

function formatPairingCode(code) {
  const clean = String(code || '').replace(/[^A-Z0-9]/gi, '').toUpperCase();
  return clean.length === 8 ? `${clean.slice(0, 4)}-${clean.slice(4)}` : clean;
}

async function resolveBaileysVersion() {
  if (cachedWaVersion) return cachedWaVersion;
  try {
    const persisted = await safeReadJson(VERSION_CACHE_FILE);
    if (Array.isArray(persisted?.version) && persisted.version.length === 3) {
      cachedWaVersion = persisted.version;
      // Refresh version in background without delaying cold-start connection by up to 3.5s
      void fetchLatestBaileysVersion()
        .then(({ version }) => {
          if (Array.isArray(version) && version.length === 3) {
            cachedWaVersion = version;
            return atomicWriteFileSyncDisk(VERSION_CACHE_FILE, JSON.stringify({ version })).catch(() => {});
          }
        })
        .catch(() => {});
      return cachedWaVersion;
    }
  } catch {}

  try {
    const { version } = await Promise.race([
      fetchLatestBaileysVersion(),
      new Promise((_, rej) => setTimeout(() => rej(new Error('timeout')), 3500)),
    ]);
    if (Array.isArray(version) && version.length === 3) {
      cachedWaVersion = version;
      await atomicWriteFileSyncDisk(VERSION_CACHE_FILE, JSON.stringify({ version })).catch(() => {});
      return version;
    }
  } catch {}
  return cachedWaVersion || FALLBACK_WA_VERSION;
}

async function wipeAllAuthDirs() {
  const mirrors = resolveBackupDirs();
  await fsp.rm(AUTH_DIR, { recursive: true, force: true }).catch(() => {});
  for (const m of mirrors) {
    await fsp.rm(m, { recursive: true, force: true }).catch(() => {});
  }
  savedUserJid = '';
}

function scheduleReconnect(delayMs, reasonMsg) {
  clearTimeout(reconnectTimer);
  const clamped = Math.max(400, Math.min(20_000, delayMs));
  botLog(`Reconectando em ${(clamped / 1000).toFixed(1)}s (${reasonMsg})...`);
  reconnectTimer = setTimeout(() => {
    connectWhatsApp().catch((e) => {
      botLog(`Falha ao reconectar: ${e.message}`);
      scheduleReconnect(4000, e.message);
    });
  }, clamped);
}

async function connectWhatsApp({ freshSession = false } = {}) {
  if (connectInFlight && !freshSession) return connectInFlight;
  const run = (async () => {
    clearTimeout(reconnectTimer);
    touchActivity();
    await pendingSavePromise.catch(() => {});

    if (socket) {
      const prev = socket;
      socket = null;
      try { prev.ev.removeAllListeners(); prev.end(undefined); } catch {}
    }

    if (freshSession) {
      await wipeAllAuthDirs();
      consecutive401Count = 0;
      currentPairingCode = '';
      currentQr = '';
    }

    const mirrors = resolveBackupDirs();
    const { state, saveCreds } = await useCrashProofAuthState(AUTH_DIR, mirrors);
    const hasPairedAccount = isPairedCreds(state.creds);
    if (hasPairedAccount) {
      savedUserJid = jidNormalizedUser(state.creds.me.id);
      connectionState = 'connecting';
      botLog(`Restaurando sessão salva (+${savedUserJid.split('@')[0]})...`);
    } else {
      connectionState = 'waiting_pair';
    }

    const queueSaveCreds = () => {
      const p = saveCreds().catch((e) => botLog(`Erro ao salvar credenciais: ${e.message}`));
      pendingSavePromise = p;
      return p;
    };

    installSoundStickerEncoder();
    await ensureSentRetryDiskLoaded();
    const version = await resolveBaileysVersion();
    const current = makeWASocket({
      auth: state,
      version,
      browser: Browsers.ubuntu('Chrome'),
      logger,
      markOnlineOnConnect: false,
      syncFullHistory: false,
      generateHighQualityLinkPreview: false,
      connectTimeoutMs: 20_000,
      defaultQueryTimeoutMs: 30_000,
      keepAliveIntervalMs: 25_000,
      retryRequestDelayMs: 350,
      maxMsgRetryCount: 6,
      enableAutoSessionRecreation: true,
      enableRecentMessageCache: true,
      getMessage: async (key) => lookupSentMessageForRetry(key),
      cachedGroupMetadata: async (jid) => groupMetadataMemory.get(jid),
    });
    socket = current;

    current.ev.on('creds.update', () => {
      void queueSaveCreds();
    });

    current.ev.on('connection.update', async ({ connection, lastDisconnect, qr, isNewLogin }) => {
      if (socket !== current) return;
      if (isNewLogin) {
        state.creds.registered = true;
        await queueSaveCreds();
      }
      if (qr) {
        currentQr = qr;
        if (!isPairedCreds(state.creds) && connectionState !== 'connected') {
          connectionState = 'waiting_pair';
        }
        notifyQrWaiters();
      }
      if (connection === 'open') {
        reconnectAttempt = 0;
        consecutive401Count = 0;
        connectionState = 'connected';
        currentPairingCode = '';
        currentQr = '';
        lastError = '';
        state.creds.registered = true;
        if (current.user?.id) {
          savedUserJid = jidNormalizedUser(current.user.id);
        }
        await queueSaveCreds();
        touchActivity();
        notifyConnectedWaiters(true);
        const userPhone = (savedUserJid || '').split('@')[0];
        botLog(`Conectado na conta +${userPhone}! Pronto para /fig (/s) e /figsom (/ss).`);
      }
      if (connection === 'close') {
        await pendingSavePromise.catch(() => {});
        const status = lastDisconnect?.error?.output?.statusCode;
        const reasonMsg = lastDisconnect?.error?.message || String(status || 'rede instável');

        // Protect against false boot/clock/405 disconnects: only wipe if WhatsApp explicitly returns 401 twice!
        if (status === DisconnectReason.loggedOut) {
          consecutive401Count++;
          if (consecutive401Count >= 2 || !isPairedCreds(state.creds)) {
            connectionState = 'logged_out';
            currentPairingCode = '';
            lastError = 'Aparelho desconectado no WhatsApp. Gere um novo código de 8 dígitos para reconectar.';
            botLog(lastError);
            notifyConnectedWaiters(false);
            await wipeAllAuthDirs();
            return;
          }
          botLog('Aviso 401 transitório detectado — validando sessão salva antes de descartar...');
          scheduleReconnect(2000, 'verificando sessão 401');
          return;
        }

        consecutive401Count = 0;

        // 440 connectionReplaced happens on Wi-Fi <-> 4G switch or rapid process restart — ALWAYS recover!
        if (status === DisconnectReason.connectionReplaced) {
          if (isPairedCreds(state.creds)) {
            connectionState = 'connecting';
            scheduleReconnect(3500, 'transição de rede (440)');
          }
          return;
        }

        if (!isPairedCreds(state.creds)) {
          // Don't loop endlessly when unpaired and idle
          if (currentPairingCode) {
            scheduleReconnect(2500, reasonMsg);
          } else {
            connectionState = 'waiting_pair';
          }
          return;
        }

        connectionState = 'connecting';
        const delay = status === DisconnectReason.restartRequired
          ? 500
          : Math.min(15_000, 1200 * Math.pow(1.6, Math.min(reconnectAttempt++, 5)));
        scheduleReconnect(delay, reasonMsg);
      }
    });

    current.ev.on('messages.upsert', ({ messages }) => {
      if (!Array.isArray(messages)) return;
      for (const m of messages) cacheMessage(m);
    });

    current.ev.on('groups.upsert', (groups) => {
      if (!Array.isArray(groups)) return;
      for (const g of groups) {
        if (g?.id) groupMetadataMemory.set(g.id, g);
      }
    });

    current.ev.on('groups.update', (updates) => {
      if (!Array.isArray(updates)) return;
      for (const u of updates) {
        if (!u?.id) continue;
        const prev = groupMetadataMemory.get(u.id);
        if (prev) groupMetadataMemory.set(u.id, { ...prev, ...u });
      }
    });

    current.ev.on('group-participants.update', ({ id }) => {
      if (id) groupMetadataMemory.delete(id);
    });

    current.ev.on('message-receipt.update', () => {
      touchActivity();
    });
  })();

  connectInFlight = run.finally(() => {
    connectInFlight = null;
  });
  return connectInFlight;
}

async function ensureConnectedSocket(timeoutMs = 24_000) {
  touchActivity();
  if (connectionState === 'connected' && socket?.user?.id) {
    return socket;
  }
  if (connectionState === 'logged_out') {
    throw new Error('Sessão desconectada no WhatsApp. Abra o Painel do Bot e gere um código de 8 dígitos.');
  }
  if (connectionState === 'hibernating' || !socket) {
    connectWhatsApp().catch((e) => botLog(`Aviso wake: ${e.message}`));
  }
  if (connectionState === 'waiting_pair' && !savedUserJid) {
    throw new Error('Bot ainda não conectado! Abra o Painel do Bot no WA-NI-ULTRA e conecte uma única vez com o código de 8 dígitos.');
  }

  const ok = await Promise.race([
    new Promise((resolve) => connectedWaiters.push(resolve)),
    new Promise((resolve) => setTimeout(() => resolve(false), timeoutMs)),
  ]);
  if (ok && connectionState === 'connected' && socket?.user?.id) {
    return socket;
  }
  if (connectionState === 'waiting_pair' || connectionState === 'logged_out') {
    throw new Error('Bot não pareado. Abra o Painel do Bot no WA-NI-ULTRA e conecte com o código de 8 dígitos.');
  }
  throw new Error('Aguardando conexão de internet/WhatsApp restabelecer. Tente novamente em instantes.');
}

async function handlePairRequest(rawPhone) {
  touchActivity();
  const digits = String(rawPhone || '').replace(/\D/g, '');
  if (digits.length < 10 || digits.length > 15) {
    throw new Error('Informe seu número completo com DDI + DDD (ex: 5511999999999).');
  }
  if (connectionState === 'connected' && socket?.user?.id) {
    const userPhone = jidNormalizedUser(socket.user.id).split('@')[0];
    return { ok: true, alreadyConnected: true, userPhone };
  }

  botLog(`Preparando pareamento por código para +${digits}...`);
  const qrPromise = new Promise((resolve) => qrReadyWaiters.push(resolve));
  await connectWhatsApp({ freshSession: true });

  await Promise.race([
    qrPromise,
    new Promise((resolve) => setTimeout(resolve, 6500)),
  ]);

  if (!socket) throw new Error('Socket indisponível para pareamento.');
  const rawCode = await socket.requestPairingCode(digits);
  currentPairingCode = formatPairingCode(rawCode);
  connectionState = 'waiting_pair';
  touchActivity();
  botLog(`Código de pareamento gerado: ${currentPairingCode} — toque na notificação do WhatsApp e digite o código!`);
  return { ok: true, pairingCode: currentPairingCode };
}

function normalizeTargetJid(rawJid, isSelfChat) {
  const selfNorm = jidNormalizedUser(socket?.user?.id || savedUserJid || '');
  if (isSelfChat && selfNorm) return selfNorm;
  if (!rawJid) return selfNorm;
  const trimmed = String(rawJid).trim();
  if (trimmed.endsWith('@g.us') || trimmed.endsWith('@lid') || trimmed.endsWith('@s.whatsapp.net')) {
    const norm = jidNormalizedUser(trimmed);
    const myPhone = selfNorm.split('@')[0];
    const targetPhone = norm.split('@')[0];
    if (myPhone && targetPhone === myPhone) return selfNorm;
    return norm;
  }
  const digits = trimmed.replace(/\D/g, '');
  if (digits) return `${digits}@s.whatsapp.net`;
  return selfNorm;
}

async function retryWithReconnect(fn) {
  try {
    return await fn();
  } catch (err) {
    botLog(`Reenviando após oscilação de rede (${err.message})...`);
    await new Promise((r) => setTimeout(r, 1200));
    await ensureConnectedSocket(15_000);
    return await fn();
  }
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > 30 * 1024 * 1024) {
        reject(new Error('Payload muito grande'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      try {
        const str = Buffer.concat(chunks).toString('utf8');
        resolve(str ? JSON.parse(str) : {});
      } catch {
        reject(new Error('JSON inválido'));
      }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, obj) {
  const payload = Buffer.from(JSON.stringify(obj), 'utf8');
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': String(payload.length),
    Connection: 'close',
  });
  res.end(payload);
}

export function startDaemonServer(port = PORT) {
  installSoundStickerEncoder();
  const server = http.createServer(async (req, res) => {
    try {
      const url = req.url || '/';
      if (req.method === 'GET' && url.startsWith('/status')) {
        if (url.includes('keepAwake=1')) {
          touchActivity();
          if (connectionState === 'hibernating') {
            connectWhatsApp().catch(() => {});
          }
        }
        const userJid = socket?.user?.id ? jidNormalizedUser(socket.user.id) : savedUserJid;
        const userPhone = userJid ? userJid.split('@')[0] : '';
        return sendJson(res, 200, {
          ok: true,
          state: connectionState,
          userJid,
          userPhone,
          pairingCode: currentPairingCode,
          hasQr: Boolean(currentQr),
          lastError,
          logs: logRing.slice(-40),
        });
      }

      if (req.method === 'POST' && url === '/poke-network') {
        touchActivity();
        if (connectionState !== 'connected' && connectionState !== 'waiting_pair') {
          reconnectAttempt = 0;
          botLog('Rede Wi-Fi/Dados restabelecida — reconectando imediatamente...');
          connectWhatsApp().catch((e) => botLog(`Erro poke-network: ${e.message}`));
        }
        return sendJson(res, 200, { ok: true, state: connectionState });
      }

      if (req.method === 'POST' && url === '/pair') {
        const body = await readJsonBody(req);
        const result = await handlePairRequest(body.phone);
        return sendJson(res, 200, result);
      }

      if (req.method === 'POST' && url === '/logout') {
        botLog('Limpando sessão conectada a pedido do usuário...');
        try { await socket?.logout(); } catch {}
        await connectWhatsApp({ freshSession: true });
        return sendJson(res, 200, { ok: true, state: connectionState });
      }

      if (req.method === 'POST' && url === '/send-sticker') {
        activeOpsCount++;
        try {
          const body = await readJsonBody(req);
          if (!body.webpBase64) {
            return sendJson(res, 400, { ok: false, error: 'webpBase64 é obrigatório.' });
          }
          const activeSock = await ensureConnectedSocket(24_000);
          const stickerBuf = Buffer.from(body.webpBase64, 'base64');
          const cachedMsg = body.keyId ? recentMessages.get(body.keyId) : undefined;
          const targetJid = cachedMsg?.key?.remoteJid || normalizeTargetJid(body.chatJid, Boolean(body.isSelfChat));
          const safeQuoted = cachedMsg?.message && cachedMsg.key?.remoteJid === targetJid ? cachedMsg : undefined;

          botLog(`Enviando Figurinha (${Math.round(stickerBuf.length / 1024)}KB WebP) para ${targetJid}...`);
          const msgId = await retryWithReconnect(async () =>
            sendPlainSticker(socket || activeSock, targetJid, {
              sticker: stickerBuf,
              isAnimated: body.isAnimated,
              packName: body.packName || 'WA-NI-ULTRA',
              author: body.author || '@NickC137',
              quoted: safeQuoted,
            })
          );
          touchActivity();
          botLog(`Figurinha enviada com sucesso! (id=${msgId})`);
          return sendJson(res, 200, { ok: true, messageId: msgId, targetJid });
        } finally {
          activeOpsCount = Math.max(0, activeOpsCount - 1);
          touchActivity();
        }
      }

      if (req.method === 'POST' && url === '/send-sound-sticker') {
        activeOpsCount++;
        try {
          const body = await readJsonBody(req);
          if (!body.webpBase64 || !body.opusBase64) {
            return sendJson(res, 400, { ok: false, error: 'webpBase64 e opusBase64 são obrigatórios.' });
          }
          const activeSock = await ensureConnectedSocket(24_000);
          const stickerBuf = Buffer.from(body.webpBase64, 'base64');
          const audioBuf = Buffer.from(body.opusBase64, 'base64');
          const cachedMsg = body.keyId ? recentMessages.get(body.keyId) : undefined;
          const targetJid = cachedMsg?.key?.remoteJid || normalizeTargetJid(body.chatJid, Boolean(body.isSelfChat));
          const safeQuoted = cachedMsg?.message && cachedMsg.key?.remoteJid === targetJid ? cachedMsg : undefined;

          botLog(`Enviando Figurinha com Som 🔊 (${Math.round(stickerBuf.length / 1024)}KB WebP + ${Math.round(audioBuf.length / 1024)}KB Opus) para ${targetJid}...`);
          const msgId = await retryWithReconnect(async () =>
            sendSoundSticker(socket || activeSock, targetJid, {
              sticker: stickerBuf,
              audio: audioBuf,
              durationMs: Number(body.durationMs || 3000),
              isAnimated: body.isAnimated,
              packName: body.packName || 'WA-NI-ULTRA',
              author: body.author || '@NickC137',
              quoted: safeQuoted,
            })
          );
          touchActivity();
          botLog(`Figurinha com Som enviada com sucesso! (id=${msgId})`);
          return sendJson(res, 200, { ok: true, messageId: msgId, targetJid });
        } finally {
          activeOpsCount = Math.max(0, activeOpsCount - 1);
          touchActivity();
        }
      }

      if (req.method === 'POST' && url === '/download-media') {
        touchActivity();
        const body = await readJsonBody(req);
        const cachedMsg = body.keyId ? recentMessages.get(body.keyId) : undefined;
        if (!cachedMsg) {
          return sendJson(res, 404, { ok: false, error: 'Mensagem não encontrada no cache recente.' });
        }
        const buf = await downloadMediaMessage(
          cachedMsg,
          'buffer',
          {},
          { logger, reuploadRequest: socket?.updateMediaMessage }
        );
        return sendJson(res, 200, { ok: true, mediaBase64: Buffer.from(buf).toString('base64') });
      }

      return sendJson(res, 404, { ok: false, error: 'Rota não encontrada' });
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      lastError = message;
      botLog(`Erro na API: ${message}`);
      return sendJson(res, 500, { ok: false, error: message });
    }
  });

  server.listen(port, '127.0.0.1', () => {
    botLog(`Motor sob demanda ativo em 127.0.0.1:${port}`);
    touchActivity();
    connectWhatsApp().catch((e) => {
      botLog(`Aviso inicial: ${e.message}`);
      scheduleReconnect(3000, e.message);
    });
  });
  return server;
}

if (process.env.BOT_TEST_MODE !== '1') {
  process.on('uncaughtException', (err) => botLog(`Exceção capturada: ${err?.message || err}`));
  process.on('unhandledRejection', (err) => botLog(`Promise capturada: ${err?.message || err}`));
  startDaemonServer(PORT);
}

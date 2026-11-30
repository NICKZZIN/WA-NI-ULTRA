/**
 * WA-NI-ULTRA Embedded Sound-Sticker Engine (Node.js + @whiskeysockets/baileys 7.0.0-rc14).
 *
 * Direct integration of:
 * - `whatsapp-figurinhas-com-som/src/sound-sticker.ts` & `src/webp.ts` (134 -> 1 -> 26 -> 26 wrapper + HKDFv3 streamingSidecar)
 * - `kuebot-figurinhas/src/soundsticker.js` (EXIF 0x5741 `sound-sha256` + `🔊` + animated & static support)
 * - Localhost control server on 127.0.0.1:39871 for 8-digit Pairing Code & Sound Sticker dispatch.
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

export { proto, encodeWAMessage, encryptedStream };

const FIELD_STICKER = 26;
const FIELD_STICKER_AUDIO = 26;
const FIELD_SOUND_WRAPPER = 134;
const FIELD_FUTURE_PROOF_MESSAGE = 1;
const SIDECAR_CHUNK = 64 * 1024;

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

/**
 * Injects EXIF 0x5741 containing `emojis: ['🔊']` and `sound-sha256` (exact format of kuebot & WhatsApp).
 */
export function tagSoundStickerWebp(webp, ogg, { packName = 'WA-NI-ULTRA', author = '@NickC137' } = {}) {
  const info = inspectWebp(webp);
  const soundSha = createHash('sha256').update(ogg).digest('base64');
  const metaObj = {
    'sticker-pack-id': makePackId(packName, author),
    'sticker-pack-name': packName || 'WA-NI-ULTRA',
    'sticker-pack-publisher': author || '@NickC137',
    emojis: ['🔊'],
    'sound-sha256': soundSha,
  };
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

export async function sendSoundSticker(socket, jid, input) {
  if (!socket?.user?.id) throw new Error('Motor de som ainda não está conectado ao WhatsApp.');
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

  installSoundStickerEncoder();
  await socket.relayMessage(jid, content, { messageId: message.key.id });
  return message.key.id;
}

// ---------------------------------------------------------------------------
// Daemon Runtime & Localhost Control Server (127.0.0.1:39871)
// ---------------------------------------------------------------------------

const DATA_DIR = RESOLVED_DATA_DIR;
const AUTH_DIR = path.join(DATA_DIR, 'sessao');
const PORT = Number(process.env.BOT_PORT || 39871);
const logger = pino({ level: 'silent' });

function resolveBackupDir() {
  try {
    const ptr = path.join(DATA_DIR, 'backup_path.txt');
    if (fs.existsSync(ptr)) {
      const p = fs.readFileSync(ptr, 'utf8').trim();
      if (p) return p;
    }
  } catch {}
  return '';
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

export async function useCrashProofAuthState(folder, backupFolder = '') {
  await fsp.mkdir(folder, { recursive: true });
  if (backupFolder) {
    await fsp.mkdir(backupFolder, { recursive: true }).catch(() => {});
  }

  const fixFileName = (file) => String(file || '').replace(/\//g, '__').replace(/:/g, '-');

  // If primary creds.json is missing/corrupt (e.g. hard reboot or app reinstall), recover from .bak or external backup!
  let creds = await safeReadJson(path.join(folder, 'creds.json'));
  if (!creds || (!creds.account && !creds.noiseKey)) {
    const fromBak = await safeReadJson(path.join(folder, 'creds.json.bak'));
    if (fromBak?.noiseKey) {
      creds = fromBak;
      await atomicWriteFileSyncDisk(path.join(folder, 'creds.json'), JSON.stringify(creds, BufferJSON.replacer)).catch(() => {});
    } else if (backupFolder) {
      const fromExt = await safeReadJson(path.join(backupFolder, 'creds.json'));
      if (fromExt?.account && fromExt?.me?.id) {
        try {
          const extFiles = await fsp.readdir(backupFolder);
          for (const f of extFiles) {
            if (f.endsWith('.json')) {
              await fsp.copyFile(path.join(backupFolder, f), path.join(folder, f)).catch(() => {});
            }
          }
          creds = fromExt;
        } catch {}
      }
    }
  }

  if (!creds) {
    creds = initAuthCreds();
  }

  // Clean half-finished pairing state (if user generated code before reboot without completing link)
  const hasValidPairing = Boolean(creds.account && creds.me?.id && String(creds.me.id).includes(':'));
  if (hasValidPairing) {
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
      if (safeName === 'creds.json' && data?.account && data?.me?.id) {
        await atomicWriteFileSyncDisk(path.join(folder, 'creds.json.bak'), serialized).catch(() => {});
      }
      if (backupFolder) {
        await atomicWriteFileSyncDisk(path.join(backupFolder, safeName), serialized).catch(() => {});
      }
    });
  };

  const readData = async (file) => {
    const safeName = fixFileName(file);
    const primaryPath = path.join(folder, safeName);
    let val = await safeReadJson(primaryPath);
    if (val == null && backupFolder) {
      val = await safeReadJson(path.join(backupFolder, safeName));
    }
    return val;
  };

  const removeData = (file) => {
    const safeName = fixFileName(file);
    const primaryPath = path.join(folder, safeName);
    return enqueueFileOp(primaryPath, async () => {
      await fsp.unlink(primaryPath).catch(() => {});
      if (backupFolder) {
        await fsp.unlink(path.join(backupFolder, safeName)).catch(() => {});
      }
    });
  };

  return {
    state: {
      creds,
      keys: {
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
      },
    },
    saveCreds: () => {
      if (creds.account && creds.me?.id && String(creds.me.id).includes(':')) {
        creds.registered = true;
      }
      return writeData(creds, 'creds.json');
    },
  };
}

let socket = null;
let connectionState = 'starting'; // starting | waiting_pair | connecting | connected | logged_out
let currentPairingCode = '';
let currentQr = '';
let lastError = '';
let reconnectAttempt = 0;
let reconnectTimer = null;
let cachedWaVersion = null;
let qrReadyWaiters = [];
let pendingSavePromise = Promise.resolve();

const logRing = [];
function botLog(msg) {
  const line = `[${new Date().toLocaleTimeString('pt-BR')}] [SomEngine] ${msg}`;
  console.log(line);
  logRing.push(line);
  if (logRing.length > 120) logRing.shift();
}

// Cache recent messages by key.id so we have exact remoteJid & quoted WAMessage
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

function formatPairingCode(code) {
  const clean = String(code || '').replace(/[^A-Z0-9]/gi, '').toUpperCase();
  return clean.length === 8 ? `${clean.slice(0, 4)}-${clean.slice(4)}` : clean;
}

async function resolveBaileysVersion() {
  if (cachedWaVersion) return cachedWaVersion;
  try {
    const { version } = await Promise.race([
      fetchLatestBaileysVersion(),
      new Promise((_, rej) => setTimeout(() => rej(new Error('timeout')), 5000)),
    ]);
    if (Array.isArray(version) && version.length === 3) {
      cachedWaVersion = version;
      return version;
    }
  } catch {}
  return undefined;
}

async function wipeAllAuthDirs() {
  const backupDir = resolveBackupDir();
  await fsp.rm(AUTH_DIR, { recursive: true, force: true }).catch(() => {});
  if (backupDir) {
    await fsp.rm(backupDir, { recursive: true, force: true }).catch(() => {});
  }
}

async function connectWhatsApp({ freshSession = false } = {}) {
  clearTimeout(reconnectTimer);
  await pendingSavePromise.catch(() => {});

  if (socket) {
    const prev = socket;
    socket = null;
    try { prev.ev.removeAllListeners(); prev.end(undefined); } catch {}
  }

  if (freshSession) {
    await wipeAllAuthDirs();
    currentPairingCode = '';
    currentQr = '';
  }

  const backupDir = resolveBackupDir();
  const { state, saveCreds } = await useCrashProofAuthState(AUTH_DIR, backupDir);
  const hasPairedAccount = Boolean(state.creds?.account && state.creds?.me?.id);
  connectionState = hasPairedAccount ? 'connecting' : 'waiting_pair';
  if (hasPairedAccount) {
    botLog(`Restaurando sessão salva (+${jidNormalizedUser(state.creds.me.id).split('@')[0]})...`);
  }

  const queueSaveCreds = () => {
    const p = saveCreds().catch((e) => botLog(`Erro ao salvar credenciais: ${e.message}`));
    pendingSavePromise = p;
    return p;
  };

  const version = await resolveBaileysVersion();
  const current = makeWASocket({
    auth: state,
    ...(version ? { version } : {}),
    browser: Browsers.ubuntu('Chrome'),
    logger,
    markOnlineOnConnect: false,
    syncFullHistory: false,
    generateHighQualityLinkPreview: false,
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
      if (!state.creds?.account && connectionState !== 'connected') {
        connectionState = 'waiting_pair';
      }
      notifyQrWaiters();
    }
    if (connection === 'open') {
      reconnectAttempt = 0;
      connectionState = 'connected';
      currentPairingCode = '';
      currentQr = '';
      lastError = '';
      state.creds.registered = true;
      await queueSaveCreds();
      const userPhone = jidNormalizedUser(current.user?.id || '').split('@')[0];
      botLog(`Conectado e salvo com sucesso na conta +${userPhone}! Pronto para /figsom 🔊`);
    }
    if (connection === 'close') {
      await pendingSavePromise.catch(() => {});
      const status = lastDisconnect?.error?.output?.statusCode;
      const reasonMsg = lastDisconnect?.error?.message || String(status || 'desconhecido');
      if (status === DisconnectReason.loggedOut) {
        connectionState = 'logged_out';
        currentPairingCode = '';
        lastError = 'Sessão desconectada pelo WhatsApp. Gere um novo código de 8 dígitos para reconectar.';
        botLog(lastError);
        await wipeAllAuthDirs();
        return;
      }
      if (status === DisconnectReason.connectionReplaced) {
        lastError = 'Sessão substituída por outra conexão.';
        botLog(lastError);
        return;
      }
      if (state.creds?.account) {
        connectionState = 'connecting';
      }
      const delay = status === DisconnectReason.restartRequired
        ? 600
        : Math.min(25_000, 1500 * Math.pow(1.7, Math.min(reconnectAttempt++, 5)));
      botLog(`Reconectando em ${(delay / 1000).toFixed(1)}s (motivo: ${reasonMsg})...`);
      clearTimeout(reconnectTimer);
      reconnectTimer = setTimeout(() => {
        connectWhatsApp().catch((e) => botLog(`Erro ao reconectar: ${e.message}`));
      }, delay);
    }
  });

  current.ev.on('messages.upsert', ({ messages }) => {
    if (!Array.isArray(messages)) return;
    for (const m of messages) cacheMessage(m);
  });
}

async function handlePairRequest(rawPhone) {
  const digits = String(rawPhone || '').replace(/\D/g, '');
  if (digits.length < 10 || digits.length > 15) {
    throw new Error('Informe seu número completo com DDI + DDD (ex: 5511999999999).');
  }
  if (connectionState === 'connected' && socket?.user?.id) {
    const userPhone = jidNormalizedUser(socket.user.id).split('@')[0];
    return { ok: true, alreadyConnected: true, userPhone };
  }

  // Always start a clean unregistered socket before requesting a fresh 8-digit pairing code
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
  botLog(`Código de pareamento gerado: ${currentPairingCode} — toque na notificação do WhatsApp e digite o código!`);
  return { ok: true, pairingCode: currentPairingCode };
}

function normalizeTargetJid(rawJid, isSelfChat) {
  const selfNorm = jidNormalizedUser(socket?.user?.id || '');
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

async function retryOnce(fn) {
  try {
    return await fn();
  } catch (err) {
    botLog(`Tentando reenvio após falha temporária: ${err.message}`);
    await new Promise((r) => setTimeout(r, 1200));
    return await fn();
  }
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > 25 * 1024 * 1024) {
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
      } catch (e) {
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
        const userJid = socket?.user?.id ? jidNormalizedUser(socket.user.id) : '';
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

      if (req.method === 'POST' && url === '/send-sound-sticker') {
        const body = await readJsonBody(req);
        if (connectionState !== 'connected' || !socket?.user?.id) {
          return sendJson(res, 503, {
            ok: false,
            error: 'Motor de figurinhas com som não está pareado. Abra o Painel do Bot no WA-NI-ULTRA e conecte com o código de 8 dígitos.',
          });
        }
        if (!body.webpBase64 || !body.opusBase64) {
          return sendJson(res, 400, { ok: false, error: 'webpBase64 e opusBase64 são obrigatórios.' });
        }

        const stickerBuf = Buffer.from(body.webpBase64, 'base64');
        const audioBuf = Buffer.from(body.opusBase64, 'base64');
        const cachedMsg = body.keyId ? recentMessages.get(body.keyId) : undefined;
        const targetJid = cachedMsg?.key?.remoteJid || normalizeTargetJid(body.chatJid, Boolean(body.isSelfChat));

        botLog(`Enviando Figurinha com Som 🔊 (${Math.round(stickerBuf.length / 1024)}KB WebP + ${Math.round(audioBuf.length / 1024)}KB Opus) para ${targetJid}...`);
        const msgId = await retryOnce(() =>
          sendSoundSticker(socket, targetJid, {
            sticker: stickerBuf,
            audio: audioBuf,
            durationMs: Number(body.durationMs || 3000),
            isAnimated: body.isAnimated,
            packName: body.packName || 'WA-NI-ULTRA',
            author: body.author || '@NickC137',
            quoted: cachedMsg,
          })
        );

        if (cachedMsg?.key) {
          socket.sendMessage(targetJid, { react: { text: '🔊', key: cachedMsg.key } }).catch(() => {});
        }
        botLog(`Figurinha com Som enviada com sucesso! (id=${msgId})`);
        return sendJson(res, 200, { ok: true, messageId: msgId, targetJid });
      }

      if (req.method === 'POST' && url === '/download-media') {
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
    botLog(`Servidor local ativo em 127.0.0.1:${port}`);
    connectWhatsApp().catch((e) => botLog(`Erro inicial ao conectar: ${e.message}`));
  });
  return server;
}

if (process.env.BOT_TEST_MODE !== '1') {
  process.on('uncaughtException', (err) => botLog(`Exceção não tratada: ${err?.message || err}`));
  process.on('unhandledRejection', (err) => botLog(`Promise rejeitada: ${err?.message || err}`));
  startDaemonServer(PORT);
}

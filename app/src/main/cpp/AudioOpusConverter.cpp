#include <jni.h>
#include <string>
#include <opusenc.h>

extern "C" JNIEXPORT jlong JNICALL
Java_com_wmods_wppenhacer_xposed_utils_AudioOpusConverter_nativeInitOpusEncoder(
    JNIEnv *env,
    jclass /*clazz*/,
    jstring outputPath,
    jint sampleRate,
    jint channels,
    jint bitrateBps
) {
    const char *path = env->GetStringUTFChars(outputPath, nullptr);

    int error = 0;
    OggOpusComments *comments = ope_comments_create();
    ope_comments_add(comments, "ENCODER", "WA-NI-ULTRA");

    OggOpusEnc *enc = ope_encoder_create_file(path, comments, sampleRate, channels, 0, &error);

    env->ReleaseStringUTFChars(outputPath, path);
    ope_comments_destroy(comments);

    if (error != OPE_OK || !enc) {
        return 0;
    }

    const int safeBitrate = (bitrateBps >= 16000 && bitrateBps <= 128000) ? bitrateBps : 64000;
    ope_encoder_ctl(enc, OPUS_SET_BITRATE(safeBitrate));
    ope_encoder_ctl(enc, OPUS_SET_VBR(1));
    ope_encoder_ctl(enc, OPUS_SET_APPLICATION(OPUS_APPLICATION_AUDIO));

    return reinterpret_cast<jlong>(enc);
}

extern "C" JNIEXPORT void JNICALL
Java_com_wmods_wppenhacer_xposed_utils_AudioOpusConverter_nativeEncodeOpus(JNIEnv *env, jclass /*clazz*/, jlong handle, jbyteArray pcm, jint length) {
    if (handle == 0 || pcm == nullptr || length <= 0) return;
    auto *enc = reinterpret_cast<OggOpusEnc *>(handle);

    auto *pcmData = static_cast<jbyte *>(env->GetPrimitiveArrayCritical(pcm, nullptr));
    if (!pcmData) return;
    const int frames = length / 2;
    ope_encoder_write(enc, reinterpret_cast<const opus_int16 *>(pcmData), frames);
    env->ReleasePrimitiveArrayCritical(pcm, pcmData, JNI_ABORT);
}

extern "C" JNIEXPORT void JNICALL
Java_com_wmods_wppenhacer_xposed_utils_AudioOpusConverter_nativeCloseOpusEncoder(JNIEnv * /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) return;
    auto *enc = reinterpret_cast<OggOpusEnc *>(handle);
    ope_encoder_drain(enc);
    ope_encoder_destroy(enc);
}

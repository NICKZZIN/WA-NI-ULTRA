#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <string>
#include <vector>

#define LOG_TAG "WaeSoundBotJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef int (*NodeStartFn)(int argc, char** argv);

struct PipeLogContext {
    int readFd;
    std::string logFilePath;
};

static void* pipeLoggerThread(void* arg) {
    auto* ctx = static_cast<PipeLogContext*>(arg);
    FILE* logFile = nullptr;
    if (!ctx->logFilePath.empty()) {
        logFile = fopen(ctx->logFilePath.c_str(), "a");
    }

    char buf[1024];
    std::string lineBuf;
    ssize_t n;
    while ((n = read(ctx->readFd, buf, sizeof(buf) - 1)) > 0) {
        buf[n] = '\0';
        lineBuf.append(buf, static_cast<size_t>(n));
        size_t pos;
        while ((pos = lineBuf.find('\n')) != std::string::npos) {
            std::string line = lineBuf.substr(0, pos);
            lineBuf.erase(0, pos + 1);
            if (!line.empty()) {
                LOGI("%s", line.c_str());
                if (logFile) {
                    fprintf(logFile, "%s\n", line.c_str());
                    fflush(logFile);
                }
            }
        }
    }
    if (!lineBuf.empty()) {
        LOGI("%s", lineBuf.c_str());
        if (logFile) {
            fprintf(logFile, "%s\n", lineBuf.c_str());
            fflush(logFile);
        }
    }
    if (logFile) fclose(logFile);
    close(ctx->readFd);
    delete ctx;
    return nullptr;
}

struct NodeLaunchArgs {
    NodeStartFn fn;
    int argc;
    char** argv;
    char* contiguousBlock;
    int exitCode;
};

static void* nodeWorkerThread(void* arg) {
    auto* launch = static_cast<NodeLaunchArgs*>(arg);
    LOGI("Starting embedded Node.js runtime (argc=%d)...", launch->argc);
    launch->exitCode = launch->fn(launch->argc, launch->argv);
    LOGI("Node.js runtime exited with code %d", launch->exitCode);
    return nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_wmods_wppenhacer_service_NodeBridge_nativeStartNode(
    JNIEnv* env,
    jclass /*clazz*/,
    jobjectArray argsArray,
    jstring dataDirJ,
    jstring certPathJ,
    jstring logFilePathJ
) {
    const char* dataDirC = dataDirJ ? env->GetStringUTFChars(dataDirJ, nullptr) : "";
    const char* certPathC = certPathJ ? env->GetStringUTFChars(certPathJ, nullptr) : "";
    const char* logFileC = logFilePathJ ? env->GetStringUTFChars(logFilePathJ, nullptr) : "";

    std::string dataDir(dataDirC);
    std::string certPath(certPathC);
    std::string logFile(logFileC);

    if (dataDirJ) env->ReleaseStringUTFChars(dataDirJ, dataDirC);
    if (certPathJ) env->ReleaseStringUTFChars(certPathJ, certPathC);
    if (logFilePathJ) env->ReleaseStringUTFChars(logFilePathJ, logFileC);

    if (!dataDir.empty()) {
        setenv("BOT_DATA_DIR", dataDir.c_str(), 1);
        setenv("HOME", dataDir.c_str(), 1);
        setenv("TMPDIR", dataDir.c_str(), 1);
    }
    if (!certPath.empty()) {
        setenv("SSL_CERT_FILE", certPath.c_str(), 1);
        setenv("NODE_EXTRA_CA_CERTS", certPath.c_str(), 1);
    }
    setenv("BOT_PORT", "39871", 1);
    setenv("AUTO_EXIT_ON_IDLE", "1", 1);
    setenv("BOT_IDLE_MS", "120000", 1);

    // Redirect stdout/stderr into Android logcat + log file
    int pipeFds[2];
    if (pipe(pipeFds) == 0) {
        setvbuf(stdout, nullptr, _IOLBF, 0);
        setvbuf(stderr, nullptr, _IONBF, 0);
        dup2(pipeFds[1], STDOUT_FILENO);
        dup2(pipeFds[1], STDERR_FILENO);
        close(pipeFds[1]);

        auto* pipeCtx = new PipeLogContext{pipeFds[0], logFile};
        pthread_t loggerTid;
        if (pthread_create(&loggerTid, nullptr, pipeLoggerThread, pipeCtx) == 0) {
            pthread_detach(loggerTid);
        } else {
            close(pipeFds[0]);
            delete pipeCtx;
        }
    }

    // Resolve node::Start(int, char**) directly from libnode_bot.so handle inside classloader namespace
    void* sym = nullptr;
    void* handle = dlopen("libnode_bot.so", RTLD_NOW);
    if (!handle) {
        handle = dlopen("libnode_bot.so", RTLD_LAZY);
    }
    if (handle) {
        sym = dlsym(handle, "_ZN4node5StartEiPPc");
        if (!sym) sym = dlsym(handle, "main");
    } else {
        LOGE("dlopen(libnode_bot.so) warning: %s", dlerror());
        sym = dlsym(RTLD_DEFAULT, "_ZN4node5StartEiPPc");
    }
    if (!sym) {
        LOGE("Could not resolve _ZN4node5StartEiPPc in libnode_bot.so");
        return -2;
    }

    jsize argc = env->GetArrayLength(argsArray);
    std::vector<std::string> argsVec;
    argsVec.reserve(static_cast<size_t>(argc));
    size_t totalBytes = 0;

    for (jsize i = 0; i < argc; i++) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(argsArray, i));
        const char* cstr = env->GetStringUTFChars(jstr, nullptr);
        std::string s(cstr ? cstr : "");
        if (cstr) env->ReleaseStringUTFChars(jstr, cstr);
        env->DeleteLocalRef(jstr);
        totalBytes += s.size() + 1;
        argsVec.push_back(std::move(s));
    }

    // libuv uv_setup_args requires argv strings to live in a single contiguous memory block
    char* block = static_cast<char*>(calloc(totalBytes + 16, 1));
    char** argv = static_cast<char**>(calloc(static_cast<size_t>(argc) + 1, sizeof(char*)));
    if (!block || !argv) {
        free(block);
        free(argv);
        return -3;
    }

    char* cursor = block;
    for (jsize i = 0; i < argc; i++) {
        size_t len = argsVec[i].size();
        memcpy(cursor, argsVec[i].c_str(), len + 1);
        argv[i] = cursor;
        cursor += len + 1;
    }
    argv[argc] = nullptr;

    NodeLaunchArgs launch{
        reinterpret_cast<NodeStartFn>(sym),
        static_cast<int>(argc),
        argv,
        block,
        0
    };

    // Run Node V8 on a dedicated pthread with an 8 MB stack (JVM threads default to 1 MB)
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 8 * 1024 * 1024);

    pthread_t workerTid;
    int rc = pthread_create(&workerTid, &attr, nodeWorkerThread, &launch);
    pthread_attr_destroy(&attr);

    if (rc != 0) {
        LOGE("pthread_create failed: %d", rc);
        free(block);
        free(argv);
        return -4;
    }

    pthread_join(workerTid, nullptr);
    free(block);
    free(argv);
    return launch.exitCode;
}

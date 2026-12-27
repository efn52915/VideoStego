#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <limits.h>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../../../Common/StdOutStream.h"
#include "../../../7zip/UI/Console/ConsoleClose.h"

extern int Main2(int numArgs, char *args[]);
CStdOutStream *g_StdStream = nullptr;
CStdOutStream *g_ErrStream = nullptr;

namespace {
std::mutex g_engineMutex;

void emitLine(JNIEnv *env, jobject callback, jmethodID method, const std::string &line) {
    if (line.empty()) return;
    jstring value = env->NewStringUTF(line.c_str());
    if (!value) return;
    env->CallVoidMethod(callback, method, value);
    env->DeleteLocalRef(value);
    if (env->ExceptionCheck()) env->ExceptionClear();
}
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_videostego_archive_NativeSevenZipBridge_nativeRun(
    JNIEnv *env, jobject,
    jobjectArray javaArgs, jstring javaWorkingDirectory,
    jobject cancelCallback, jobject outputCallback) {
    if (!javaArgs || !javaWorkingDirectory || !cancelCallback || !outputCallback) return -1;

    jclass cancelClass = env->GetObjectClass(cancelCallback);
    jmethodID cancelMethod = env->GetMethodID(cancelClass, "isCancelled", "()Z");
    jclass outputClass = env->GetObjectClass(outputCallback);
    jmethodID outputMethod = env->GetMethodID(outputClass, "onOutput", "(Ljava/lang/String;)V");
    if (!cancelMethod || !outputMethod || env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }

    std::vector<std::string> storage;
    const jsize count = env->GetArrayLength(javaArgs);
    storage.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(javaArgs, i));
        if (!value) return -1;
        const char *utf = env->GetStringUTFChars(value, nullptr);
        if (!utf) return -1;
        storage.emplace_back(utf);
        env->ReleaseStringUTFChars(value, utf);
        env->DeleteLocalRef(value);
    }
    std::vector<char *> argv;
    argv.reserve(storage.size());
    for (auto &arg : storage) argv.push_back(const_cast<char *>(arg.c_str()));

    const char *workingUtf = env->GetStringUTFChars(javaWorkingDirectory, nullptr);
    if (!workingUtf) return -1;
    const std::string workingDirectory(workingUtf);
    env->ReleaseStringUTFChars(javaWorkingDirectory, workingUtf);

    std::lock_guard<std::mutex> lock(g_engineMutex);
    char previousDirectory[PATH_MAX];
    if (!getcwd(previousDirectory, sizeof(previousDirectory))) return -1;
    if (chdir(workingDirectory.c_str()) != 0) return -1;
    int pipeFd[2];
    if (pipe(pipeFd) != 0) { chdir(previousDirectory); return -1; }
    FILE *pipeStream = fdopen(pipeFd[1], "w");
    if (!pipeStream) {
        close(pipeFd[0]);
        close(pipeFd[1]);
        chdir(previousDirectory);
        return -1;
    }
    setvbuf(pipeStream, nullptr, _IONBF, 0);

    CStdOutStream savedOut = g_StdOut;
    CStdOutStream savedErr = g_StdErr;
    CStdOutStream *savedStdStream = g_StdStream;
    CStdOutStream *savedErrStream = g_ErrStream;
    g_StdOut = CStdOutStream(pipeStream);
    g_StdErr = CStdOutStream(pipeStream);
    g_StdStream = &g_StdOut;
    g_ErrStream = &g_StdErr;
    NConsoleClose::g_BreakCounter = 0;

    std::atomic<int> result{-1};
    std::atomic<bool> signalHandlerReady{false};
    std::thread engine([&]() {
        try {
            NConsoleClose::CCtrlHandlerSetter signalHandler;
            signalHandlerReady.store(true);
            result.store(Main2(static_cast<int>(argv.size()), argv.data()));
        } catch (...) {
            result.store(2);
        }
        fflush(pipeStream);
        fclose(pipeStream);
    });

    std::string pending;
    char buffer[2048];
    bool cancellationSent = false;
    bool pipeClosed = false;
    while (!pipeClosed) {
        pollfd descriptor{pipeFd[0], POLLIN | POLLHUP, 0};
        const int ready = poll(&descriptor, 1, 100);
        if (ready < 0 && errno != EINTR) break;
        if (ready > 0 && (descriptor.revents & (POLLIN | POLLHUP))) {
            const ssize_t bytes = read(pipeFd[0], buffer, sizeof(buffer));
            if (bytes <= 0) {
                pipeClosed = true;
            } else {
                for (ssize_t i = 0; i < bytes; ++i) {
                    const char ch = buffer[i];
                    if (ch == '\n' || ch == '\r') {
                        emitLine(env, outputCallback, outputMethod, pending);
                        pending.clear();
                    } else if (pending.size() < 8192) {
                        pending.push_back(ch);
                    }
                }
            }
        }
        if (!cancellationSent && signalHandlerReady.load()) {
            const jboolean cancelled = env->CallBooleanMethod(cancelCallback, cancelMethod);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                cancellationSent = true;
                pthread_kill(engine.native_handle(), SIGINT);
            } else if (cancelled == JNI_TRUE) {
                cancellationSent = true;
                pthread_kill(engine.native_handle(), SIGINT);
            }
        }
    }
    if (!pending.empty()) emitLine(env, outputCallback, outputMethod, pending);
    close(pipeFd[0]);
    if (engine.joinable()) engine.join();

    g_StdOut = savedOut;
    g_StdErr = savedErr;
    g_StdStream = savedStdStream;
    g_ErrStream = savedErrStream;
    NConsoleClose::g_BreakCounter = 0;
    chdir(previousDirectory);

    env->DeleteLocalRef(cancelClass);
    env->DeleteLocalRef(outputClass);
    return result.load();
}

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
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "../../../Common/StdOutStream.h"
#include "../../../7zip/UI/Console/ConsoleClose.h"

extern int Main2(int numArgs, char *args[]);
CStdOutStream *g_StdStream = nullptr;
CStdOutStream *g_ErrStream = nullptr;

namespace {
std::mutex g_engineMutex;

void appendUtf8(std::string &out, uint32_t cp) {
    if (cp <= 0x7F) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FF) {
        out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0xFFFF) {
        out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

bool javaStringToUtf8(JNIEnv *env, jstring value, std::string &out) {
    if (!value) return false;
    const jsize length = env->GetStringLength(value);
    const jchar *chars = env->GetStringChars(value, nullptr);
    if (!chars) return false;
    out.clear();
    out.reserve(static_cast<size_t>(length) * 3);
    for (jsize i = 0; i < length; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF) {
            if (i + 1 < length && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
                cp = 0x10000 + (((cp - 0xD800) << 10) | (chars[++i] - 0xDC00));
            } else {
                cp = 0xFFFD;
            }
        } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
            cp = 0xFFFD;
        }
        if (cp == 0) {
            env->ReleaseStringChars(value, chars);
            return false; // argv and filesystem paths cannot contain embedded NUL.
        }
        appendUtf8(out, cp);
    }
    env->ReleaseStringChars(value, chars);
    return true;
}

jstring utf8ToJavaString(JNIEnv *env, const std::string &input) {
    std::vector<jchar> utf16;
    utf16.reserve(input.size());
    size_t i = 0;
    while (i < input.size()) {
        const uint8_t first = static_cast<uint8_t>(input[i]);
        uint32_t cp = 0xFFFD;
        size_t count = 1;
        if (first <= 0x7F) {
            cp = first;
        } else if (first >= 0xC2 && first <= 0xDF && i + 1 < input.size()) {
            const uint8_t b1 = static_cast<uint8_t>(input[i + 1]);
            if ((b1 & 0xC0) == 0x80) { cp = ((first & 0x1F) << 6) | (b1 & 0x3F); count = 2; }
        } else if (first >= 0xE0 && first <= 0xEF && i + 2 < input.size()) {
            const uint8_t b1 = static_cast<uint8_t>(input[i + 1]);
            const uint8_t b2 = static_cast<uint8_t>(input[i + 2]);
            const bool valid = (b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 &&
                !(first == 0xE0 && b1 < 0xA0) && !(first == 0xED && b1 >= 0xA0);
            if (valid) { cp = ((first & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F); count = 3; }
        } else if (first >= 0xF0 && first <= 0xF4 && i + 3 < input.size()) {
            const uint8_t b1 = static_cast<uint8_t>(input[i + 1]);
            const uint8_t b2 = static_cast<uint8_t>(input[i + 2]);
            const uint8_t b3 = static_cast<uint8_t>(input[i + 3]);
            const bool valid = (b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 && (b3 & 0xC0) == 0x80 &&
                !(first == 0xF0 && b1 < 0x90) && !(first == 0xF4 && b1 > 0x8F);
            if (valid) { cp = ((first & 0x07) << 18) | ((b1 & 0x3F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F); count = 4; }
        }
        i += count;
        if (cp <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(utf16.empty() ? nullptr : utf16.data(), static_cast<jsize>(utf16.size()));
}

void emitLine(JNIEnv *env, jobject callback, jmethodID method, const std::string &line) {
    if (line.empty()) return;
    jstring value = utf8ToJavaString(env, line);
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
        std::string utf8;
        const bool converted = javaStringToUtf8(env, value, utf8);
        env->DeleteLocalRef(value);
        if (!converted) return -1;
        storage.emplace_back(std::move(utf8));
    }
    std::vector<char *> argv;
    argv.reserve(storage.size());
    for (auto &arg : storage) argv.push_back(const_cast<char *>(arg.c_str()));

    std::string workingDirectory;
    if (!javaStringToUtf8(env, javaWorkingDirectory, workingDirectory)) return -1;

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

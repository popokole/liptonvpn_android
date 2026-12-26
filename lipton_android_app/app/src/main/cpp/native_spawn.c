#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <poll.h>
#include <sys/prctl.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

/* LiptonVpnService owns one tun2socks process. Serialize all reaping with kill. */
static pthread_mutex_t child_lock = PTHREAD_MUTEX_INITIALIZER;
static pid_t child_pid;

static int is_running(pid_t pid) {
    return TEMP_FAILURE_RETRY(waitpid(pid, NULL, WNOHANG)) == 0;
}

static int stop_child(pid_t pid) {
    /* A zombie is reaped here. ECHILD also means we must not signal this PID. */
    if (!is_running(pid)) return 0;
    if (TEMP_FAILURE_RETRY(kill(pid, SIGKILL)) < 0 && errno != ESRCH) return -1;
    return TEMP_FAILURE_RETRY(waitpid(pid, NULL, 0)) == pid || errno == ECHILD ? 0 : -1;
}

static void *watch_child(void *arg) {
    pthread_detach(pthread_self());
    pid_t pid = (pid_t) (intptr_t) arg;
    siginfo_t info;
    /* Leave the PID reserved until we hold child_lock, even if Kotlin misses EOF. */
    TEMP_FAILURE_RETRY(waitid(P_PID, pid, &info, WEXITED | WNOWAIT));
    pthread_mutex_lock(&child_lock);
    if (child_pid == pid && !is_running(pid)) child_pid = 0;
    pthread_mutex_unlock(&child_lock);
    return NULL;
}

static int parse_tun_fd(const char *s) {
    int fd = 0;
    for (; *s; s++) {
        if (*s < '0' || *s > '9') return -1;
        int digit = *s - '0';
        if (fd > (INT_MAX - digit) / 10) return -1;
        fd = fd * 10 + digit;
    }
    /* Validate before pipe2 can reuse a closed descriptor number. */
    if (fd <= STDERR_FILENO || TEMP_FAILURE_RETRY(fcntl(fd, F_GETFD)) < 0) return -1;
    return fd;
}

static int open_pipe(int fds[2]) {
    if (TEMP_FAILURE_RETRY(pipe2(fds, O_CLOEXEC)) < 0) return -1;
    /* Neither pipe may overlap the child's stdout/stderr redirection. */
    for (int i = 0; i < 2; i++) {
        if (fds[i] > STDERR_FILENO) continue;
        int fd = TEMP_FAILURE_RETRY(fcntl(fds[i], F_DUPFD_CLOEXEC, STDERR_FILENO + 1));
        if (fd < 0) {
            close(fds[0]);
            close(fds[1]);
            return -1;
        }
        close(fds[i]);
        fds[i] = fd;
    }
    return 0;
}

/* After fork in a multithreaded VM only async-signal-safe calls are allowed. */
static _Noreturn void exec_child(char **argv, int tun_fd, int output[2], int status[2], pid_t parent) {
    // The launcher is a persistent thread. Do not retain Android's TUN when it dies.
    if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0L, 0L, 0L) < 0 || getppid() != parent) goto fail;
    close(status[0]);
    close(output[0]);
    if (TEMP_FAILURE_RETRY(dup2(output[1], STDOUT_FILENO)) < 0 ||
        TEMP_FAILURE_RETRY(dup2(output[1], STDERR_FILENO)) < 0) goto fail;
    close(output[1]);

    /* Android's ParcelFileDescriptor.dup() may set FD_CLOEXEC on the TUN fd. */
    if (tun_fd >= 0) {
        if (tun_fd == status[1]) goto fail;
        int flags = TEMP_FAILURE_RETRY(fcntl(tun_fd, F_GETFD));
        if (flags < 0 ||
            TEMP_FAILURE_RETRY(fcntl(tun_fd, F_SETFD, flags & ~FD_CLOEXEC)) < 0) goto fail;
    }
    TEMP_FAILURE_RETRY(execve(argv[0], argv, environ));

fail:
    /* Successful exec closes status[1] automatically. Any byte means failure. */
    TEMP_FAILURE_RETRY(write(status[1], "!", 1));
    _exit(127);
}

static int spawn_child(JNIEnv *env, jintArray result, char **argv, int tun_fd) {
    if (child_pid && is_running(child_pid)) return -1;
    child_pid = 0;

    int output[2], status[2];
    if (open_pipe(output) < 0) return -1;
    if (open_pipe(status) < 0) {
        close(output[0]);
        close(output[1]);
        return -1;
    }

    const pid_t parent = getpid();
    pid_t pid = TEMP_FAILURE_RETRY(fork());
    if (pid == 0) exec_child(argv, tun_fd, output, status, parent);

    close(output[1]);
    close(status[1]);
    char error;
    struct pollfd ready = { .fd = status[0], .events = POLLIN };
    ssize_t n = pid > 0 && TEMP_FAILURE_RETRY(poll(&ready, 1, 5000)) > 0
            ? TEMP_FAILURE_RETRY(read(status[0], &error, 1)) : -1;
    close(status[0]);
    if (pid < 0) goto fail;
    if (n < 0) goto stop;
    if (n > 0) {
        TEMP_FAILURE_RETRY(waitpid(pid, NULL, 0));
        goto fail;
    }
    if (!is_running(pid)) goto fail;

    jint values[2] = {(jint) pid, (jint) output[0]};
    (*env)->SetIntArrayRegion(env, result, 0, 2, values);
    if ((*env)->ExceptionCheck(env)) goto stop;

    pthread_t watcher;
    if (pthread_create(&watcher, NULL, watch_child, (void *) (intptr_t) pid) != 0) goto stop;
    child_pid = pid;
    return 0;

stop:
    stop_child(pid);
fail:
    close(output[0]);
    return -1;
}

JNIEXPORT jintArray JNICALL
Java_com_lipton_vpn_service_LiptonVpnService_nativeSpawn(
        JNIEnv *env, jobject thiz, jobjectArray jArgs) {
    if (!jArgs) return NULL;
    jsize argc = (*env)->GetArrayLength(env, jArgs);
    jintArray result = NULL;
    char **argv = NULL;
    int tun_fd = -1;
    if ((*env)->ExceptionCheck(env) || argc <= 0) goto fail;

    argv = calloc((size_t) argc + 1, sizeof(*argv));
    if (!argv) goto fail;
    for (jsize i = 0; i < argc; i++) {
        jstring js = (jstring) (*env)->GetObjectArrayElement(env, jArgs, i);
        if (!js || (*env)->ExceptionCheck(env)) goto fail;
        const char *s = (*env)->GetStringUTFChars(env, js, NULL);
        if (s) {
            argv[i] = strdup(s);
            (*env)->ReleaseStringUTFChars(env, js, s);
        }
        (*env)->DeleteLocalRef(env, js);
        if (!argv[i] || (*env)->ExceptionCheck(env)) goto fail;

        if (strncmp(argv[i], "fd://", 5) == 0) {
            if (tun_fd >= 0) goto fail;
            tun_fd = parse_tun_fd(argv[i] + 5);
            if (tun_fd < 0) goto fail;
        }
    }
    if (!argv[0][0]) goto fail;
    result = (*env)->NewIntArray(env, 2);
    if (!result || (*env)->ExceptionCheck(env)) goto fail;

    pthread_mutex_lock(&child_lock);
    int ok = spawn_child(env, result, argv, tun_fd) == 0;
    pthread_mutex_unlock(&child_lock);
    if (ok) goto done;

fail:
    /* Return null on JNI failure too, so the caller still closes its detached TUN fd. */
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    result = NULL;
done:
    if (argv) {
        for (jsize i = 0; argv[i]; i++) free(argv[i]);
        free(argv);
    }
    return result;
}

JNIEXPORT void JNICALL
Java_com_lipton_vpn_service_LiptonVpnService_nativeKill(
        JNIEnv *env, jobject thiz, jint pid) {
    if (pid <= 0) return;
    pthread_mutex_lock(&child_lock);
    if (child_pid == pid && stop_child(child_pid) == 0) child_pid = 0;
    pthread_mutex_unlock(&child_lock);
}

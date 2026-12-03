/*
 * libmnbe_java.so — minimal `java` launcher for the embedded, Bionic-linked OpenJDK.
 *
 * Android (targetSdk >= 29) forbids exec() of files in app-private storage, but the
 * APK's native library directory is executable. This program is built as a PIE
 * executable, packaged as lib<name>.so (so the package manager extracts it into
 * nativeLibraryDir), and started with ProcessBuilder by the build engine. It then
 * dlopen()s $MNBE_JAVA_HOME/lib/server/libjvm.so — mapping libraries from app storage
 * is still permitted - and runs a main class exactly like the stock launcher:
 *
 *   libmnbe_java.so [-Dx=y | -Xmx.. | -XX:.. | --add-opens=..]... -cp <classpath> <main-class> [args...]
 *
 * The JVM runs on a dedicated thread with a large stack (as the JDK launcher does) because
 * HotSpot does not support running on the primordial thread with guard pages.
 */
// strdup() and friends are POSIX, not C11: request them explicitly (glibc hides them under -std=c11).
#define _POSIX_C_SOURCE 200809L

#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#if defined(__ANDROID__) && defined(__aarch64__)
#include <malloc.h>
#include <sys/prctl.h>
#include <sys/system_properties.h>
#endif

/* The NDK's jni.h stops at JNI_VERSION_1_6 (Dalvik/ART); the bundled HotSpot accepts 1.8. */
#ifndef JNI_VERSION_1_8
#define JNI_VERSION_1_8 0x00010008
#endif

typedef jint (JNICALL *CreateJavaVM_t)(JavaVM **, void **, void *);

struct launch {
    int n_options;
    JavaVMOption *options;
    const char *main_class;
    int argc;
    char **argv;
    int exit_code;
};

#if defined(__ANDROID__) && defined(__aarch64__)
/*
 * Heap pointer tagging (Android 11+, arm64): bionic enables Top-Byte-Ignore tagging for every
 * exec'd executable — the app's android:allowNativeHeapPointerTagging only covers the app
 * process itself. malloc() then returns pointers with a tag in bits 56-63 and free() aborts
 * with "Pointer tag for 0x... was truncated" when the tag is lost. HotSpot (which packs
 * pointers into narrower fields in places) trips over this, so downgrade tagging to NONE
 * before libjvm is loaded. Downgrading is explicitly supported; pointers allocated earlier
 * are still untagged correctly on free().
 */
#define MNBE_M_BIONIC_SET_HEAP_TAGGING_LEVEL (-204) /* public mallopt option, Android 12+ */
#define MNBE_M_SET_HEAP_TAGGING_LEVEL_R 8           /* android_mallopt opcode, Android 11 only */
#define MNBE_M_HEAP_TAGGING_LEVEL_NONE 0
#ifndef PR_GET_TAGGED_ADDR_CTRL
#define PR_GET_TAGGED_ADDR_CTRL 56
#endif

static int device_sdk(void) {
    char value[PROP_VALUE_MAX] = {0};
    if (__system_property_get("ro.build.version.sdk", value) <= 0) return 0;
    return atoi(value);
}

static void disable_heap_pointer_tagging(void) {
    if (mallopt(MNBE_M_BIONIC_SET_HEAP_TAGGING_LEVEL, MNBE_M_HEAP_TAGGING_LEVEL_NONE) == 1) return;
    if (device_sdk() == 30) {
        /* Android 11 only exposes this through the (exported, but not in the NDK) android_mallopt. */
        typedef int (*android_mallopt_t)(int, void *, size_t);
        void *libc = dlopen("libc.so", RTLD_NOW);
        android_mallopt_t am = libc ? (android_mallopt_t) dlsym(libc, "android_mallopt") : NULL;
        int level = MNBE_M_HEAP_TAGGING_LEVEL_NONE;
        if (am != NULL && am(MNBE_M_SET_HEAP_TAGGING_LEVEL_R, &level, sizeof(level))) return;
    }
    int ctrl = prctl(PR_GET_TAGGED_ADDR_CTRL, 0, 0, 0, 0);
    if (ctrl > 0 && (ctrl & 1)) {
        fprintf(stderr, "mnbe_java: warning: could not disable heap pointer tagging (Android %d)\n", device_sdk());
    }
}
#endif

static void die(const char *msg) {
    fprintf(stderr, "mnbe_java: %s\n", msg);
    fflush(stderr);
    _exit(1);
}

static jint JNICALL on_exit_hook(jint code) {
    fflush(stdout);
    fflush(stderr);
    _exit(code);
    return 0;
}

static void JNICALL on_abort_hook(void) {
    fprintf(stderr, "mnbe_java: the JVM aborted\n");
    fflush(stderr);
    _exit(134);
}

static void *java_main(void *arg) {
    struct launch *l = (struct launch *) arg;
    const char *home = getenv("MNBE_JAVA_HOME");
    if (home == NULL || home[0] == '\0') home = getenv("JAVA_HOME");
    if (home == NULL || home[0] == '\0') die("MNBE_JAVA_HOME is not set");

    char path[4096];
    snprintf(path, sizeof(path), "%s/lib/server/libjvm.so", home);
    void *jvm = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (jvm == NULL) {
        fprintf(stderr, "mnbe_java: cannot load %s: %s\n", path, dlerror());
        l->exit_code = 127;
        return NULL;
    }
    CreateJavaVM_t create = (CreateJavaVM_t) dlsym(jvm, "JNI_CreateJavaVM");
    if (create == NULL) die("JNI_CreateJavaVM not found in libjvm.so");

    JavaVMInitArgs args;
    memset(&args, 0, sizeof(args));
    args.version = JNI_VERSION_1_8;
    args.nOptions = l->n_options;
    args.options = l->options;
    args.ignoreUnrecognized = JNI_FALSE;

    JavaVM *vm = NULL;
    JNIEnv *env = NULL;
    jint rc = create(&vm, (void **) &env, &args);
    if (rc != JNI_OK) {
        fprintf(stderr, "mnbe_java: JNI_CreateJavaVM failed (%d)\n", (int) rc);
        l->exit_code = rc == JNI_ENOMEM ? 137 : 1;
        return NULL;
    }

    char *cls_name = strdup(l->main_class);
    for (char *p = cls_name; *p; p++) if (*p == '.') *p = '/';
    jclass main_cls = (*env)->FindClass(env, cls_name);
    free(cls_name);
    if (main_cls == NULL) {
        (*env)->ExceptionDescribe(env);
        fprintf(stderr, "mnbe_java: main class %s not found\n", l->main_class);
        l->exit_code = 1;
        (*vm)->DestroyJavaVM(vm);
        return NULL;
    }
    jmethodID main_id = (*env)->GetStaticMethodID(env, main_cls, "main", "([Ljava/lang/String;)V");
    if (main_id == NULL) {
        (*env)->ExceptionDescribe(env);
        l->exit_code = 1;
        (*vm)->DestroyJavaVM(vm);
        return NULL;
    }
    jclass string_cls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray jargs = (*env)->NewObjectArray(env, l->argc, string_cls, NULL);
    for (int i = 0; i < l->argc; i++) {
        jstring s = (*env)->NewStringUTF(env, l->argv[i]);
        (*env)->SetObjectArrayElement(env, jargs, i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    (*env)->CallStaticVoidMethod(env, main_cls, main_id, jargs);
    l->exit_code = 0;
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        l->exit_code = 1;
    }
    /* Waits for non-daemon threads, like the stock launcher. */
    if ((*vm)->DetachCurrentThread(vm) != JNI_OK) l->exit_code = l->exit_code ? l->exit_code : 1;
    (*vm)->DestroyJavaVM(vm);
    return NULL;
}

static size_t parse_size(const char *s) {
    char *end = NULL;
    unsigned long long v = strtoull(s, &end, 10);
    if (end && (*end == 'k' || *end == 'K')) v *= 1024ULL;
    else if (end && (*end == 'm' || *end == 'M')) v *= 1024ULL * 1024ULL;
    else if (end && (*end == 'g' || *end == 'G')) v *= 1024ULL * 1024ULL * 1024ULL;
    return (size_t) v;
}

int main(int argc, char **argv) {
#if defined(__ANDROID__) && defined(__aarch64__)
    disable_heap_pointer_tagging(); /* must run before libjvm is loaded */
#endif
    struct launch l;
    memset(&l, 0, sizeof(l));
    l.options = calloc((size_t) argc + 4, sizeof(JavaVMOption));
    if (l.options == NULL) die("out of memory");
    size_t stack = 8u * 1024u * 1024u;
    int i = 1;
    for (; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-cp") == 0 || strcmp(a, "-classpath") == 0 || strcmp(a, "--class-path") == 0) {
            if (i + 1 >= argc) die("missing value for -cp");
            size_t len = strlen(argv[i + 1]) + 32;
            char *opt = malloc(len);
            snprintf(opt, len, "-Djava.class.path=%s", argv[i + 1]);
            l.options[l.n_options++].optionString = opt;
            i++;
            continue;
        }
        if (a[0] != '-') break;
        if (strncmp(a, "-Xss", 4) == 0) stack = parse_size(a + 4) + 1024u * 1024u;
        l.options[l.n_options++].optionString = (char *) a;
    }
    if (i >= argc) die("usage: libmnbe_java.so [jvm options] -cp <classpath> <main-class> [args]");
    l.options[l.n_options].optionString = "exit";
    l.options[l.n_options++].extraInfo = (void *) on_exit_hook;
    l.options[l.n_options].optionString = "abort";
    l.options[l.n_options++].extraInfo = (void *) on_abort_hook;
    l.main_class = argv[i];
    l.argc = argc - i - 1;
    l.argv = argv + i + 1;

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    if (stack < 2u * 1024u * 1024u) stack = 2u * 1024u * 1024u;
    pthread_attr_setstacksize(&attr, stack);
    pthread_t tid;
    int err = pthread_create(&tid, &attr, java_main, &l);
    pthread_attr_destroy(&attr);
    if (err != 0) {
        fprintf(stderr, "mnbe_java: pthread_create failed: %s\n", strerror(err));
        return 1;
    }
    pthread_join(tid, NULL);
    fflush(stdout);
    fflush(stderr);
    return l.exit_code;
}

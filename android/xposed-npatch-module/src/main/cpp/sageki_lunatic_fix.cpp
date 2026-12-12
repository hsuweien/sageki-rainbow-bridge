#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <unistd.h>

#include <atomic>
#include <cstdint>
#include <cstring>

#include "shadowhook.h"

namespace {

constexpr const char* kLogTag = "SagekiLunaticFix";

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, kLogTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, kLogTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kLogTag, __VA_ARGS__)

struct Il2CppDomain;
struct Il2CppAssembly;
struct Il2CppImage;
struct Il2CppClass;
struct MethodInfo;
struct FieldInfo;
struct PropertyInfo;
struct Il2CppThread;
struct Il2CppObject;
struct Il2CppArray;
struct Il2CppException;

using fn_il2cpp_domain_get = Il2CppDomain* (*)();
using fn_il2cpp_domain_get_assemblies = const Il2CppAssembly** (*)(const Il2CppDomain* domain, size_t* size);
using fn_il2cpp_assembly_get_image = const Il2CppImage* (*)(const Il2CppAssembly* assembly);
using fn_il2cpp_image_get_name = const char* (*)(const Il2CppImage* image);
using fn_il2cpp_thread_attach = Il2CppThread* (*)(Il2CppDomain* domain);
using fn_il2cpp_thread_detach = void (*)(Il2CppThread* thread);
using fn_il2cpp_class_from_name = Il2CppClass* (*)(const Il2CppImage* image, const char* namespaze, const char* name);
using fn_il2cpp_class_get_parent = Il2CppClass* (*)(Il2CppClass* klass);
using fn_il2cpp_class_get_methods = const MethodInfo* (*)(Il2CppClass* klass, void** iter);
using fn_il2cpp_class_get_method_from_name = const MethodInfo* (*)(Il2CppClass* klass, const char* name, int argsCount);
using fn_il2cpp_class_get_field_from_name = FieldInfo* (*)(Il2CppClass* klass, const char* name);
using fn_il2cpp_class_get_property_from_name = const PropertyInfo* (*)(Il2CppClass* klass, const char* name);
using fn_il2cpp_property_get_get_method = const MethodInfo* (*)(const PropertyInfo* prop);
using fn_il2cpp_method_get_name = const char* (*)(const MethodInfo* method);
using fn_il2cpp_method_get_param_count = uint32_t (*)(const MethodInfo* method);
using fn_il2cpp_method_is_instance = bool (*)(const MethodInfo* method);
using fn_il2cpp_field_get_offset = size_t (*)(FieldInfo* field);
using fn_il2cpp_array_length = uint32_t (*)(Il2CppArray* array);
using fn_il2cpp_array_object_header_size = uint32_t (*)();
using fn_il2cpp_runtime_invoke = Il2CppObject* (*)(const MethodInfo* method, void* obj, void** params, Il2CppException** exc);

struct Il2CppApi {
    fn_il2cpp_domain_get domain_get = nullptr;
    fn_il2cpp_domain_get_assemblies domain_get_assemblies = nullptr;
    fn_il2cpp_assembly_get_image assembly_get_image = nullptr;
    fn_il2cpp_image_get_name image_get_name = nullptr;
    fn_il2cpp_thread_attach thread_attach = nullptr;
    fn_il2cpp_thread_detach thread_detach = nullptr;
    fn_il2cpp_class_from_name class_from_name = nullptr;
    fn_il2cpp_class_get_parent class_get_parent = nullptr;
    fn_il2cpp_class_get_methods class_get_methods = nullptr;
    fn_il2cpp_class_get_method_from_name class_get_method_from_name = nullptr;
    fn_il2cpp_class_get_field_from_name class_get_field_from_name = nullptr;
    fn_il2cpp_class_get_property_from_name class_get_property_from_name = nullptr;
    fn_il2cpp_property_get_get_method property_get_get_method = nullptr;
    fn_il2cpp_method_get_name method_get_name = nullptr;
    fn_il2cpp_method_get_param_count method_get_param_count = nullptr;
    fn_il2cpp_method_is_instance method_is_instance = nullptr;
    fn_il2cpp_field_get_offset field_get_offset = nullptr;
    fn_il2cpp_array_length array_length = nullptr;
    fn_il2cpp_array_object_header_size array_object_header_size = nullptr;
    fn_il2cpp_runtime_invoke runtime_invoke = nullptr;
};

Il2CppApi g_api{};

const MethodInfo* g_dataMgrGetInstance = nullptr;
const MethodInfo* g_dataMgrGetMusicData = nullptr;
const MethodInfo* g_musicDataGetFumenData = nullptr;
size_t g_fumenIsExistOffset = 0;
uint32_t g_arrayHeaderSize = 0;
std::atomic<bool> g_metadataReady{false};

std::atomic<bool> g_installStarted{false};

using fn_TryBeginNativeDirectoryJoin_Static = uint8_t (*)(
    uint32_t hostIp, int32_t musicId, int32_t difficulty, void* arg3, void* arg4, const void* methodInfo);

using fn_TryBeginNativeDirectoryJoin_Inst = uint8_t (*)(
    void* self, int32_t musicId, int32_t difficulty, void* arg2, void* arg3, void* arg4, const void* methodInfo);

using fn_ReadCollabRelaySong = void* (*)(
    void* self, int32_t musicId, int32_t selectedDifficulty, const void* methodInfo);

fn_TryBeginNativeDirectoryJoin_Static g_origJoinStatic = nullptr;
fn_TryBeginNativeDirectoryJoin_Inst g_origJoinInst = nullptr;
fn_ReadCollabRelaySong g_origReadCollabRelaySong = nullptr;

template <typename T>
bool resolveSym(void* handle, const char* name, T& out) {
    void* p = dlsym(handle, name);
    if (!p) {
        LOGE("Missing symbol in libil2cpp.so: %s", name);
        return false;
    }
    out = reinterpret_cast<T>(p);
    return true;
}

bool initIl2CppApi(void* handle) {
    return resolveSym(handle, "il2cpp_domain_get", g_api.domain_get) &&
           resolveSym(handle, "il2cpp_domain_get_assemblies", g_api.domain_get_assemblies) &&
           resolveSym(handle, "il2cpp_assembly_get_image", g_api.assembly_get_image) &&
           resolveSym(handle, "il2cpp_image_get_name", g_api.image_get_name) &&
           resolveSym(handle, "il2cpp_thread_attach", g_api.thread_attach) &&
           resolveSym(handle, "il2cpp_thread_detach", g_api.thread_detach) &&
           resolveSym(handle, "il2cpp_class_from_name", g_api.class_from_name) &&
           resolveSym(handle, "il2cpp_class_get_parent", g_api.class_get_parent) &&
           resolveSym(handle, "il2cpp_class_get_methods", g_api.class_get_methods) &&
           resolveSym(handle, "il2cpp_class_get_method_from_name", g_api.class_get_method_from_name) &&
           resolveSym(handle, "il2cpp_class_get_field_from_name", g_api.class_get_field_from_name) &&
           resolveSym(handle, "il2cpp_class_get_property_from_name", g_api.class_get_property_from_name) &&
           resolveSym(handle, "il2cpp_property_get_get_method", g_api.property_get_get_method) &&
           resolveSym(handle, "il2cpp_method_get_name", g_api.method_get_name) &&
           resolveSym(handle, "il2cpp_method_get_param_count", g_api.method_get_param_count) &&
           resolveSym(handle, "il2cpp_method_is_instance", g_api.method_is_instance) &&
           resolveSym(handle, "il2cpp_field_get_offset", g_api.field_get_offset) &&
           resolveSym(handle, "il2cpp_array_length", g_api.array_length) &&
           resolveSym(handle, "il2cpp_array_object_header_size", g_api.array_object_header_size) &&
           resolveSym(handle, "il2cpp_runtime_invoke", g_api.runtime_invoke);
}

bool imageNameMatches(const char* actual, const char* baseName) {
    if (!actual || !baseName) return false;
    if (std::strcmp(actual, baseName) == 0) return true;
    size_t len = std::strlen(baseName);
    return std::strncmp(actual, baseName, len) == 0 && std::strcmp(actual + len, ".dll") == 0;
}

const Il2CppImage* findImage(Il2CppDomain* domain, const char* baseName) {
    size_t count = 0;
    const Il2CppAssembly** assemblies = g_api.domain_get_assemblies(domain, &count);
    if (!assemblies || count == 0) return nullptr;
    for (size_t i = 0; i < count; ++i) {
        if (!assemblies[i]) continue;
        const Il2CppImage* img = g_api.assembly_get_image(assemblies[i]);
        if (!img) continue;
        const char* name = g_api.image_get_name(img);
        if (imageNameMatches(name, baseName)) {
            return img;
        }
    }
    return nullptr;
}

const MethodInfo* findPropertyGetterInHierarchy(Il2CppClass* klass, const char* propName, const char* fallbackMethodName) {
    for (Il2CppClass* cur = klass; cur != nullptr; cur = g_api.class_get_parent(cur)) {
        const PropertyInfo* prop = g_api.class_get_property_from_name(cur, propName);
        if (prop) {
            const MethodInfo* getter = g_api.property_get_get_method(prop);
            if (getter) return getter;
        }
        if (fallbackMethodName) {
            const MethodInfo* m = g_api.class_get_method_from_name(cur, fallbackMethodName, 0);
            if (m) return m;
        }
    }
    return nullptr;
}

bool resolveMusicMetadata(const Il2CppImage* assemblyCSharp) {
    Il2CppClass* dmClass = g_api.class_from_name(assemblyCSharp, "MU3.Data", "DataManager");
    Il2CppClass* mdClass = g_api.class_from_name(assemblyCSharp, "MU3.Data", "MusicData");
    Il2CppClass* fdClass = g_api.class_from_name(assemblyCSharp, "MU3.Data", "FumenData");
    if (!dmClass || !mdClass || !fdClass) {
        LOGE("Failed to locate MU3.Data classes (dm=%p, md=%p, fd=%p)", dmClass, mdClass, fdClass);
        return false;
    }

    g_dataMgrGetInstance = findPropertyGetterInHierarchy(dmClass, "instance", "get_instance");
    g_dataMgrGetMusicData = g_api.class_get_method_from_name(dmClass, "getMusicData", 1);
    g_musicDataGetFumenData = findPropertyGetterInHierarchy(mdClass, "fumenData", "get_fumenData");
    FieldInfo* isExistField = g_api.class_get_field_from_name(fdClass, "isExist");
    if (!g_dataMgrGetInstance || !g_dataMgrGetMusicData || !g_musicDataGetFumenData || !isExistField) {
        LOGE("Failed to resolve DataManager/MusicData/FumenData members");
        return false;
    }

    g_fumenIsExistOffset = g_api.field_get_offset(isExistField);
    g_arrayHeaderSize = g_api.array_object_header_size();
    if (g_fumenIsExistOffset == 0 || g_arrayHeaderSize == 0) {
        LOGE("Invalid field/array offsets (isExist=%zu, arrayHdr=%u)", g_fumenIsExistOffset, g_arrayHeaderSize);
        return false;
    }

    g_metadataReady.store(true, std::memory_order_release);
    LOGI("Resolved MU3.Data offsets (isExist=%zu, arrayHdr=%u)", g_fumenIsExistOffset, g_arrayHeaderSize);
    return true;
}

int32_t resolveEffectiveDifficulty(int32_t musicId, int32_t difficulty) {
    if (!g_metadataReady.load(std::memory_order_acquire)) {
        return difficulty;
    }
    if (difficulty < 0 || difficulty >= 4) {
        return difficulty;
    }

    Il2CppException* exc = nullptr;
    Il2CppObject* dm = g_api.runtime_invoke(g_dataMgrGetInstance, nullptr, nullptr, &exc);
    if (exc != nullptr || dm == nullptr) {
        return difficulty;
    }

    exc = nullptr;
    void* getMusicArgs[1] = {&musicId};
    Il2CppObject* md = g_api.runtime_invoke(g_dataMgrGetMusicData, dm, getMusicArgs, &exc);
    if (exc != nullptr || md == nullptr) {
        return difficulty;
    }

    exc = nullptr;
    Il2CppObject* fumenArrObj = g_api.runtime_invoke(g_musicDataGetFumenData, md, nullptr, &exc);
    if (exc != nullptr || fumenArrObj == nullptr) {
        return difficulty;
    }

    auto* fumenArr = reinterpret_cast<Il2CppArray*>(fumenArrObj);
    uint32_t len = g_api.array_length(fumenArr);
    if (len < 5) {
        return difficulty;
    }

    auto* elems = reinterpret_cast<const uint8_t* const*>(reinterpret_cast<const uint8_t*>(fumenArr) + g_arrayHeaderSize);
    const uint8_t* reqFumen = elems[difficulty];
    const uint8_t* lunaticFumen = elems[4];

    bool reqExists = reqFumen != nullptr && (*(reqFumen + g_fumenIsExistOffset) != 0);
    bool lunaticExists = lunaticFumen != nullptr && (*(lunaticFumen + g_fumenIsExistOffset) != 0);

    if (!reqExists && lunaticExists) {
        LOGI("Rewriting difficulty %d -> 4 (Lunatic/Re:Master) for musicId=%d", difficulty, musicId);
        return 4;
    }
    return difficulty;
}

uint8_t hook_TryBeginNativeDirectoryJoin_Static(
    uint32_t hostIp, int32_t musicId, int32_t difficulty, void* arg3, void* arg4, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, difficulty);
    return g_origJoinStatic(hostIp, musicId, effective, arg3, arg4, methodInfo);
}

uint8_t hook_TryBeginNativeDirectoryJoin_Inst(
    void* self, int32_t musicId, int32_t difficulty, void* arg2, void* arg3, void* arg4, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, difficulty);
    return g_origJoinInst(self, musicId, effective, arg2, arg3, arg4, methodInfo);
}

void* hook_ReadCollabRelaySong(
    void* self, int32_t musicId, int32_t selectedDifficulty, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, selectedDifficulty);
    return g_origReadCollabRelaySong(self, musicId, effective, methodInfo);
}

void* getNativeMethodPointer(const MethodInfo* method) {
    // In IL2CPP (including metadata v39), MethodInfo's first pointer field is methodPointer.
    return method ? *reinterpret_cast<void* const*>(method) : nullptr;
}

int installHooks(const Il2CppImage* assemblyCSharp, const Il2CppImage* patchesRuntime) {
    int hookedCount = 0;

    Il2CppClass* gameShellClass = g_api.class_from_name(patchesRuntime, "MU3", "CollabRelayGameShell");
    if (!gameShellClass) {
        LOGW("Class MU3.CollabRelayGameShell not found");
    } else {
        void* iter = nullptr;
        const MethodInfo* m = nullptr;
        while ((m = g_api.class_get_methods(gameShellClass, &iter)) != nullptr) {
            const char* name = g_api.method_get_name(m);
            if (!name || std::strcmp(name, "TryBeginNativeDirectoryJoin") != 0) continue;

            uint32_t pcnt = g_api.method_get_param_count(m);
            bool isInst = g_api.method_is_instance(m);
            void* fnPtr = getNativeMethodPointer(m);
            if (!fnPtr || pcnt != 5) {
                LOGW("Skipping TryBeginNativeDirectoryJoin overload (inst=%d, params=%u, ptr=%p)", isInst ? 1 : 0, pcnt, fnPtr);
                continue;
            }

            if (!isInst && g_origJoinStatic == nullptr) {
                void* stub = shadowhook_hook_func_addr(
                    fnPtr,
                    reinterpret_cast<void*>(&hook_TryBeginNativeDirectoryJoin_Static),
                    reinterpret_cast<void**>(&g_origJoinStatic));
                if (stub != nullptr) {
                    hookedCount++;
                    LOGI("Hooked CollabRelayGameShell::TryBeginNativeDirectoryJoin (static) @ %p", fnPtr);
                } else {
                    int err = shadowhook_get_errno();
                    LOGE("Failed to hook TryBeginNativeDirectoryJoin (static): %d (%s)", err, shadowhook_to_errmsg(err));
                }
            } else if (isInst && g_origJoinInst == nullptr) {
                void* stub = shadowhook_hook_func_addr(
                    fnPtr,
                    reinterpret_cast<void*>(&hook_TryBeginNativeDirectoryJoin_Inst),
                    reinterpret_cast<void**>(&g_origJoinInst));
                if (stub != nullptr) {
                    hookedCount++;
                    LOGI("Hooked CollabRelayGameShell::TryBeginNativeDirectoryJoin (instance) @ %p", fnPtr);
                } else {
                    int err = shadowhook_get_errno();
                    LOGE("Failed to hook TryBeginNativeDirectoryJoin (instance): %d (%s)", err, shadowhook_to_errmsg(err));
                }
            }
        }
    }

    Il2CppClass* appClass = g_api.class_from_name(assemblyCSharp, "MU3.App", "ApplicationMU3");
    if (!appClass) {
        LOGW("Class MU3.App.ApplicationMU3 not found");
    } else {
        void* iter = nullptr;
        const MethodInfo* m = nullptr;
        while ((m = g_api.class_get_methods(appClass, &iter)) != nullptr) {
            const char* name = g_api.method_get_name(m);
            if (!name || std::strcmp(name, "readCollabRelaySong") != 0) continue;

            uint32_t pcnt = g_api.method_get_param_count(m);
            bool isInst = g_api.method_is_instance(m);
            void* fnPtr = getNativeMethodPointer(m);
            if (!fnPtr || !isInst || pcnt != 2) {
                LOGW("Skipping readCollabRelaySong overload (inst=%d, params=%u, ptr=%p)", isInst ? 1 : 0, pcnt, fnPtr);
                continue;
            }

            if (g_origReadCollabRelaySong == nullptr) {
                void* stub = shadowhook_hook_func_addr(
                    fnPtr,
                    reinterpret_cast<void*>(&hook_ReadCollabRelaySong),
                    reinterpret_cast<void**>(&g_origReadCollabRelaySong));
                if (stub != nullptr) {
                    hookedCount++;
                    LOGI("Hooked ApplicationMU3::readCollabRelaySong @ %p", fnPtr);
                } else {
                    int err = shadowhook_get_errno();
                    LOGE("Failed to hook readCollabRelaySong: %d (%s)", err, shadowhook_to_errmsg(err));
                }
            }
        }
    }

    return hookedCount;
}

void* installerThread(void*) {
    int shInit = shadowhook_init(SHADOWHOOK_MODE_UNIQUE, false);
    if (shInit != 0) {
        LOGE("shadowhook_init failed: %d (%s)", shInit, shadowhook_to_errmsg(shInit));
        return nullptr;
    }

    void* il2cppHandle = nullptr;
    for (int i = 0; i < 240; ++i) {
        il2cppHandle = dlopen("libil2cpp.so", RTLD_NOLOAD);
        if (il2cppHandle) break;
        usleep(250000);
    }
    if (!il2cppHandle) {
        LOGE("Timed out waiting for libil2cpp.so");
        return nullptr;
    }

    if (!initIl2CppApi(il2cppHandle)) {
        return nullptr;
    }

    Il2CppDomain* domain = nullptr;
    for (int i = 0; i < 240; ++i) {
        domain = g_api.domain_get();
        if (domain) break;
        usleep(250000);
    }
    if (!domain) {
        LOGE("Timed out waiting for Il2CppDomain");
        return nullptr;
    }

    Il2CppThread* thread = g_api.thread_attach(domain);
    if (!thread) {
        LOGE("il2cpp_thread_attach failed");
        return nullptr;
    }

    const Il2CppImage* assemblyCSharp = nullptr;
    const Il2CppImage* patchesRuntime = nullptr;
    for (int i = 0; i < 240; ++i) {
        if (!assemblyCSharp) assemblyCSharp = findImage(domain, "Assembly-CSharp");
        if (!patchesRuntime) patchesRuntime = findImage(domain, "SaGEKI.Patches.Runtime");
        if (assemblyCSharp && patchesRuntime) break;
        usleep(250000);
    }

    if (!assemblyCSharp || !patchesRuntime) {
        LOGE("Timed out waiting for managed images (Assembly-CSharp=%p, SaGEKI.Patches.Runtime=%p)",
             assemblyCSharp, patchesRuntime);
        g_api.thread_detach(thread);
        return nullptr;
    }

    if (resolveMusicMetadata(assemblyCSharp)) {
        int hooked = installHooks(assemblyCSharp, patchesRuntime);
        LOGI("Installed %d/3 Lunatic relay hooks", hooked);
    }

    g_api.thread_detach(thread);
    return nullptr;
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_io_sageki_rainbow_xposed_LunaticFixNative_nativeInstallAsync(JNIEnv*, jclass) {
    bool expected = false;
    if (!g_installStarted.compare_exchange_strong(expected, true, std::memory_order_acq_rel)) {
        return;
    }

    pthread_t tid{};
    int rc = pthread_create(&tid, nullptr, installerThread, nullptr);
    if (rc == 0) {
        pthread_detach(tid);
    } else {
        g_installStarted.store(false, std::memory_order_release);
        LOGE("pthread_create failed: %d", rc);
    }
}

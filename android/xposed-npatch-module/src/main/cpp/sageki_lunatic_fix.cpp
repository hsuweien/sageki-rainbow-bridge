#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <jni.h>
#include <link.h>
#include <pthread.h>
#include <unistd.h>

#include <atomic>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>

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
using fn_il2cpp_object_unbox = void* (*)(Il2CppObject* obj);
using fn_il2cpp_runtime_invoke = Il2CppObject* (*)(const MethodInfo* method, void* obj, void** params, Il2CppException** exc);

using fn_shadowhook_init = int (*)(shadowhook_mode_t default_mode, bool debuggable);
using fn_shadowhook_hook_func_addr = void* (*)(void* func_addr, void* new_addr, void** orig_addr);
using fn_shadowhook_get_errno = int (*)();
using fn_shadowhook_to_errmsg = const char* (*)(int error_number);

struct ShadowHookApi {
    fn_shadowhook_init init = nullptr;
    fn_shadowhook_hook_func_addr hook_func_addr = nullptr;
    fn_shadowhook_get_errno get_errno = nullptr;
    fn_shadowhook_to_errmsg to_errmsg = nullptr;
};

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
    fn_il2cpp_object_unbox object_unbox = nullptr;
    fn_il2cpp_runtime_invoke runtime_invoke = nullptr;
};

ShadowHookApi g_sh{};
Il2CppApi g_api{};

const MethodInfo* g_dataMgrGetInstance = nullptr;
const MethodInfo* g_dataMgrGetMusicData = nullptr;
const MethodInfo* g_musicDataGetFumenData = nullptr;
const MethodInfo* g_musicDataGetIsLunatic = nullptr;
const MethodInfo* g_musicDataGetIsReMaster = nullptr;
size_t g_fumenIsExistOffset = 0;
uint32_t g_arrayHeaderSize = 0;
std::atomic<bool> g_metadataReady{false};
std::atomic<bool> g_lunaticFlagsReady{false};

std::atomic<bool> g_installStarted{false};
std::atomic<int> g_hooksInstalled{0};
std::atomic<int> g_rewriteCount{0};

std::mutex g_statusMutex;
std::string g_statusPhase = "idle";
std::string g_metaState = "pending";
std::string g_lastRewrite;
std::string g_shadowhookPath;

void setStatusPhase(const std::string& phase) {
    std::lock_guard<std::mutex> lock(g_statusMutex);
    g_statusPhase = phase;
}

void setMetaState(const std::string& state) {
    std::lock_guard<std::mutex> lock(g_statusMutex);
    g_metaState = state;
}

void recordRewrite(int32_t musicId, int32_t fromDif, int32_t toDif, const char* via) {
    g_rewriteCount.fetch_add(1, std::memory_order_relaxed);
    char buf[96];
    std::snprintf(buf, sizeof(buf), "%d:%d->%d(%s)", musicId, fromDif, toDif, via ? via : "?");
    std::lock_guard<std::mutex> lock(g_statusMutex);
    g_lastRewrite = buf;
}

std::string buildStatusString() {
    std::lock_guard<std::mutex> lock(g_statusMutex);
    std::string out = g_statusPhase;
    out += " hooks=";
    out += std::to_string(g_hooksInstalled.load(std::memory_order_relaxed));
    out += "/5 meta=";
    out += g_metaState;
    out += " rewrites=";
    out += std::to_string(g_rewriteCount.load(std::memory_order_relaxed));
    if (!g_lastRewrite.empty()) {
        out += " last=";
        out += g_lastRewrite;
    }
    return out;
}

using fn_TryBeginNativeDirectoryJoin = uint8_t (*)(
    uint32_t hostIp, int32_t musicId, int32_t difficulty, void* arg3, void* arg4, const void* methodInfo);

using fn_TryBeginNativeRecruit = uint8_t (*)(
    int32_t musicId, int32_t difficulty, void* arg2, void* arg3, const void* methodInfo);

using fn_CaptureSongSnapshot = void* (*)(
    void* self, int32_t musicId, int32_t difficulty, const void* methodInfo);

using fn_VerifyReadyChart = uint8_t (*)(
    int32_t musicId, int32_t difficulty, void* arg2, const void* methodInfo);

using fn_ReadCollabRelaySong = void* (*)(
    void* self, int32_t musicId, int32_t selectedDifficulty, const void* methodInfo);

fn_TryBeginNativeDirectoryJoin g_origJoin = nullptr;
fn_TryBeginNativeRecruit g_origRecruit = nullptr;
fn_CaptureSongSnapshot g_origCaptureSnapshot = nullptr;
fn_VerifyReadyChart g_origVerifyReadyChart = nullptr;
fn_ReadCollabRelaySong g_origReadCollabRelaySong = nullptr;

struct Il2CppElf {
    ElfW(Addr) load_bias = 0;
    const ElfW(Sym)* symtab = nullptr;
    const char* strtab = nullptr;
    size_t strsz = 0;
    const uint32_t* gnu_hash = nullptr;
    const uint32_t* sysv_hash = nullptr;
};

bool endsWith(const char* str, const char* suffix) {
    if (!str || !suffix) return false;
    size_t slen = std::strlen(str);
    size_t tlen = std::strlen(suffix);
    return slen >= tlen && std::strcmp(str + (slen - tlen), suffix) == 0;
}

uint32_t gnuHash(const char* name) {
    uint32_t h = 5381;
    for (const auto* p = reinterpret_cast<const uint8_t*>(name); *p != 0; ++p) {
        h = (h << 5) + h + *p;
    }
    return h;
}

uint32_t sysvHash(const char* name) {
    uint32_t h = 0;
    for (const auto* p = reinterpret_cast<const uint8_t*>(name); *p != 0; ++p) {
        h = (h << 4) + *p;
        uint32_t g = h & 0xF0000000u;
        if (g != 0) h ^= (g >> 24);
        h &= ~g;
    }
    return h;
}

int dlIterateIl2CppCallback(struct dl_phdr_info* info, size_t, void* data) {
    if (!info || !info->dlpi_name || !info->dlpi_phdr) return 0;
    if (std::strcmp(info->dlpi_name, "libil2cpp.so") != 0 && !endsWith(info->dlpi_name, "/libil2cpp.so")) {
        return 0;
    }

    auto* out = reinterpret_cast<Il2CppElf*>(data);
    ElfW(Addr) bias = info->dlpi_addr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& phdr = info->dlpi_phdr[i];
        if (phdr.p_type != PT_DYNAMIC) continue;

        const auto* dyn = reinterpret_cast<const ElfW(Dyn)*>(bias + phdr.p_vaddr);
        auto resolveDynPtr = [bias](ElfW(Addr) val) -> ElfW(Addr) {
            return (val < bias) ? (bias + val) : val;
        };

        Il2CppElf candidate{};
        candidate.load_bias = bias;
        for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
            switch (d->d_tag) {
                case DT_SYMTAB:
                    candidate.symtab = reinterpret_cast<const ElfW(Sym)*>(resolveDynPtr(d->d_un.d_ptr));
                    break;
                case DT_STRTAB:
                    candidate.strtab = reinterpret_cast<const char*>(resolveDynPtr(d->d_un.d_ptr));
                    break;
                case DT_STRSZ:
                    candidate.strsz = static_cast<size_t>(d->d_un.d_val);
                    break;
                case DT_GNU_HASH:
                    candidate.gnu_hash = reinterpret_cast<const uint32_t*>(resolveDynPtr(d->d_un.d_ptr));
                    break;
                case DT_HASH:
                    candidate.sysv_hash = reinterpret_cast<const uint32_t*>(resolveDynPtr(d->d_un.d_ptr));
                    break;
                default:
                    break;
            }
        }
        if (candidate.symtab && candidate.strtab && candidate.strsz > 0 &&
            (candidate.gnu_hash || candidate.sysv_hash)) {
            *out = candidate;
            LOGI("Located libil2cpp.so via dl_iterate_phdr: %s (bias=0x%llx)",
                 info->dlpi_name, static_cast<unsigned long long>(bias));
            return 1;
        }
    }
    return 0;
}

bool findLoadedIl2CppElf(Il2CppElf& out) {
    out = Il2CppElf{};
    return dl_iterate_phdr(dlIterateIl2CppCallback, &out) != 0;
}

void* lookupElfSymbol(const Il2CppElf& elf, const char* name) {
    if (!elf.symtab || !elf.strtab || !name) return nullptr;

    if (elf.gnu_hash) {
        uint32_t nbuckets = elf.gnu_hash[0];
        uint32_t symoffset = elf.gnu_hash[1];
        uint32_t bloomSize = elf.gnu_hash[2];
        const uint32_t* buckets = elf.gnu_hash + 4 + bloomSize * 2;
        const uint32_t* chains = buckets + nbuckets;

        uint32_t h = gnuHash(name);
        uint32_t idx = buckets[h % nbuckets];
        if (idx >= symoffset) {
            for (;; ++idx) {
                uint32_t c = chains[idx - symoffset];
                if (((c ^ h) & ~1u) == 0) {
                    const ElfW(Sym)& sym = elf.symtab[idx];
                    if (sym.st_shndx != SHN_UNDEF && sym.st_value != 0 && sym.st_name < elf.strsz) {
                        if (std::strcmp(elf.strtab + sym.st_name, name) == 0) {
                            return reinterpret_cast<void*>(elf.load_bias + sym.st_value);
                        }
                    }
                }
                if ((c & 1u) != 0) break;
            }
        }
    }

    if (elf.sysv_hash) {
        uint32_t nbuckets = elf.sysv_hash[0];
        uint32_t nchains = elf.sysv_hash[1];
        const uint32_t* buckets = elf.sysv_hash + 2;
        const uint32_t* chains = buckets + nbuckets;
        uint32_t h = sysvHash(name);
        for (uint32_t idx = buckets[h % nbuckets]; idx != 0 && idx < nchains; idx = chains[idx]) {
            const ElfW(Sym)& sym = elf.symtab[idx];
            if (sym.st_shndx != SHN_UNDEF && sym.st_value != 0 && sym.st_name < elf.strsz) {
                if (std::strcmp(elf.strtab + sym.st_name, name) == 0) {
                    return reinterpret_cast<void*>(elf.load_bias + sym.st_value);
                }
            }
        }
    }

    return nullptr;
}

template <typename T>
bool resolveSym(void* handle, const char* name, T& out) {
    void* p = dlsym(handle, name);
    if (!p) {
        LOGE("Missing symbol: %s", name);
        return false;
    }
    out = reinterpret_cast<T>(p);
    return true;
}

template <typename T>
bool resolveIl2CppSym(const Il2CppElf& elf, const char* name, T& out) {
    void* p = lookupElfSymbol(elf, name);
    if (!p) {
        LOGE("Missing symbol in libil2cpp.so: %s", name);
        setStatusPhase(std::string("err:il2cpp_sym:") + name);
        return false;
    }
    out = reinterpret_cast<T>(p);
    return true;
}

bool initShadowHookApi() {
    std::string hint;
    {
        std::lock_guard<std::mutex> lock(g_statusMutex);
        hint = g_shadowhookPath;
    }

    void* handle = nullptr;
    if (!hint.empty() && hint != "libshadowhook.so") {
        handle = dlopen(hint.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            LOGW("dlopen(%s) failed: %s", hint.c_str(), dlerror());
        }
    }
    if (!handle) {
        handle = dlopen("libshadowhook.so", RTLD_NOW | RTLD_NOLOAD);
    }
    if (!handle) {
        handle = dlopen("libshadowhook.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (!handle) {
        const char* err = dlerror();
        LOGE("Unable to dlopen libshadowhook.so: %s", err ? err : "unknown");
        setStatusPhase(std::string("err:shadowhook_dlopen:") + (err ? err : "unknown"));
        return false;
    }

    if (!resolveSym(handle, "shadowhook_init", g_sh.init) ||
        !resolveSym(handle, "shadowhook_hook_func_addr", g_sh.hook_func_addr) ||
        !resolveSym(handle, "shadowhook_get_errno", g_sh.get_errno) ||
        !resolveSym(handle, "shadowhook_to_errmsg", g_sh.to_errmsg)) {
        setStatusPhase("err:shadowhook_dlsym");
        return false;
    }
    return true;
}

bool initIl2CppApi(const Il2CppElf& elf) {
    return resolveIl2CppSym(elf, "il2cpp_domain_get", g_api.domain_get) &&
           resolveIl2CppSym(elf, "il2cpp_domain_get_assemblies", g_api.domain_get_assemblies) &&
           resolveIl2CppSym(elf, "il2cpp_assembly_get_image", g_api.assembly_get_image) &&
           resolveIl2CppSym(elf, "il2cpp_image_get_name", g_api.image_get_name) &&
           resolveIl2CppSym(elf, "il2cpp_thread_attach", g_api.thread_attach) &&
           resolveIl2CppSym(elf, "il2cpp_thread_detach", g_api.thread_detach) &&
           resolveIl2CppSym(elf, "il2cpp_class_from_name", g_api.class_from_name) &&
           resolveIl2CppSym(elf, "il2cpp_class_get_parent", g_api.class_get_parent) &&
           resolveIl2CppSym(elf, "il2cpp_class_get_methods", g_api.class_get_methods) &&
           resolveIl2CppSym(elf, "il2cpp_class_get_method_from_name", g_api.class_get_method_from_name) &&
           resolveIl2CppSym(elf, "il2cpp_class_get_field_from_name", g_api.class_get_field_from_name) &&
           resolveIl2CppSym(elf, "il2cpp_class_get_property_from_name", g_api.class_get_property_from_name) &&
           resolveIl2CppSym(elf, "il2cpp_property_get_get_method", g_api.property_get_get_method) &&
           resolveIl2CppSym(elf, "il2cpp_method_get_name", g_api.method_get_name) &&
           resolveIl2CppSym(elf, "il2cpp_method_get_param_count", g_api.method_get_param_count) &&
           resolveIl2CppSym(elf, "il2cpp_method_is_instance", g_api.method_is_instance) &&
           resolveIl2CppSym(elf, "il2cpp_field_get_offset", g_api.field_get_offset) &&
           resolveIl2CppSym(elf, "il2cpp_array_length", g_api.array_length) &&
           resolveIl2CppSym(elf, "il2cpp_array_object_header_size", g_api.array_object_header_size) &&
           resolveIl2CppSym(elf, "il2cpp_object_unbox", g_api.object_unbox) &&
           resolveIl2CppSym(elf, "il2cpp_runtime_invoke", g_api.runtime_invoke);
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
            void* iter = nullptr;
            const MethodInfo* it = nullptr;
            while ((it = g_api.class_get_methods(cur, &iter)) != nullptr) {
                const char* nm = g_api.method_get_name(it);
                if (nm && std::strcmp(nm, fallbackMethodName) == 0 && g_api.method_get_param_count(it) == 0) {
                    return it;
                }
            }
        }
    }
    return nullptr;
}

void resolveMusicMetadata(const Il2CppImage* assemblyCSharp) {
    Il2CppClass* dmClass = g_api.class_from_name(assemblyCSharp, "MU3.Data", "DataManager");
    Il2CppClass* mdClass = g_api.class_from_name(assemblyCSharp, "MU3.Data", "MusicData");
    Il2CppClass* fdClass = g_api.class_from_name(assemblyCSharp, "MU3.Data", "FumenData");
    if (!dmClass || !mdClass) {
        LOGW("MU3.Data classes missing (dm=%p, md=%p, fd=%p); using musicId>=8000 fallback", dmClass, mdClass, fdClass);
        setMetaState("fallback(no_class)");
        return;
    }

    g_dataMgrGetInstance = findPropertyGetterInHierarchy(dmClass, "instance", "get_instance");
    g_dataMgrGetMusicData = g_api.class_get_method_from_name(dmClass, "getMusicData", 1);
    if (!g_dataMgrGetInstance || !g_dataMgrGetMusicData) {
        LOGW("DataManager accessors missing (inst=%p, getMusic=%p); using musicId>=8000 fallback",
             g_dataMgrGetInstance, g_dataMgrGetMusicData);
        setMetaState("fallback(no_dm)");
        return;
    }

    g_musicDataGetIsLunatic = findPropertyGetterInHierarchy(mdClass, "isLunatic", "get_isLunatic");
    g_musicDataGetIsReMaster = findPropertyGetterInHierarchy(mdClass, "isReMaster", "get_isReMaster");
    if (g_musicDataGetIsLunatic || g_musicDataGetIsReMaster) {
        g_lunaticFlagsReady.store(true, std::memory_order_release);
    }

    g_musicDataGetFumenData = findPropertyGetterInHierarchy(mdClass, "fumenData", "get_fumenData");
    FieldInfo* isExistField = fdClass ? g_api.class_get_field_from_name(fdClass, "isExist") : nullptr;
    g_fumenIsExistOffset = isExistField ? g_api.field_get_offset(isExistField) : 0;
    g_arrayHeaderSize = g_api.array_object_header_size();

    if (g_musicDataGetFumenData && g_fumenIsExistOffset != 0 && g_arrayHeaderSize != 0) {
        g_metadataReady.store(true, std::memory_order_release);
        setMetaState("ok");
        LOGI("Resolved MU3.Data offsets (isExist=%zu, arrayHdr=%u, flags=%d)",
             g_fumenIsExistOffset, g_arrayHeaderSize, g_lunaticFlagsReady.load() ? 1 : 0);
    } else if (g_lunaticFlagsReady.load(std::memory_order_acquire)) {
        setMetaState("flags_only");
        LOGW("FumenData.isExist unavailable (fd=%p, fumen=%p, off=%zu); using isLunatic/isReMaster",
             fdClass, g_musicDataGetFumenData, g_fumenIsExistOffset);
    } else {
        setMetaState("fallback(no_fumen)");
        LOGW("MusicData inspection incomplete; using musicId>=8000 fallback");
    }
}

bool readUnboxedBool(const MethodInfo* getter, Il2CppObject* target) {
    if (!getter || !target) return false;
    Il2CppException* exc = nullptr;
    Il2CppObject* ret = g_api.runtime_invoke(getter, target, nullptr, &exc);
    if (exc != nullptr || ret == nullptr) return false;
    const auto* val = reinterpret_cast<const uint8_t*>(g_api.object_unbox(ret));
    return val != nullptr && *val != 0;
}

int32_t resolveEffectiveDifficulty(int32_t musicId, int32_t difficulty, const char* via) {
    if (difficulty < 0 || difficulty >= 4) {
        return difficulty;
    }

    bool metaReady = g_metadataReady.load(std::memory_order_acquire);
    bool flagsReady = g_lunaticFlagsReady.load(std::memory_order_acquire);

    if ((metaReady || flagsReady) && g_dataMgrGetInstance && g_dataMgrGetMusicData) {
        Il2CppException* exc = nullptr;
        Il2CppObject* dm = g_api.runtime_invoke(g_dataMgrGetInstance, nullptr, nullptr, &exc);
        if (exc == nullptr && dm != nullptr) {
            exc = nullptr;
            void* getMusicArgs[1] = {&musicId};
            Il2CppObject* md = g_api.runtime_invoke(g_dataMgrGetMusicData, dm, getMusicArgs, &exc);
            if (exc == nullptr && md != nullptr) {
                if (metaReady && g_musicDataGetFumenData) {
                    exc = nullptr;
                    Il2CppObject* fumenArrObj = g_api.runtime_invoke(g_musicDataGetFumenData, md, nullptr, &exc);
                    if (exc == nullptr && fumenArrObj != nullptr) {
                        auto* fumenArr = reinterpret_cast<Il2CppArray*>(fumenArrObj);
                        if (g_api.array_length(fumenArr) >= 5) {
                            auto* elems = reinterpret_cast<const uint8_t* const*>(
                                reinterpret_cast<const uint8_t*>(fumenArr) + g_arrayHeaderSize);
                            const uint8_t* reqFumen = elems[difficulty];
                            const uint8_t* lunaticFumen = elems[4];
                            bool reqExists = reqFumen != nullptr && (*(reqFumen + g_fumenIsExistOffset) != 0);
                            bool lunaticExists = lunaticFumen != nullptr && (*(lunaticFumen + g_fumenIsExistOffset) != 0);
                            if (!reqExists && lunaticExists) {
                                LOGI("[%s] Rewriting difficulty %d -> 4 (fumenData) musicId=%d", via, difficulty, musicId);
                                recordRewrite(musicId, difficulty, 4, via);
                                return 4;
                            }
                            return difficulty;
                        }
                    }
                }

                if (flagsReady &&
                    (readUnboxedBool(g_musicDataGetIsLunatic, md) || readUnboxedBool(g_musicDataGetIsReMaster, md))) {
                    LOGI("[%s] Rewriting difficulty %d -> 4 (isLunatic/isReMaster) musicId=%d", via, difficulty, musicId);
                    recordRewrite(musicId, difficulty, 4, via);
                    return 4;
                }
                return difficulty;
            }
        }
    }

    // Fallback when DataManager/MusicData metadata could not be queried
    if (musicId >= 8000) {
        LOGI("[%s] Rewriting difficulty %d -> 4 (musicId>=8000 fallback) musicId=%d", via, difficulty, musicId);
        recordRewrite(musicId, difficulty, 4, via);
        return 4;
    }
    return difficulty;
}

uint8_t hook_TryBeginNativeDirectoryJoin(
    uint32_t hostIp, int32_t musicId, int32_t difficulty, void* arg3, void* arg4, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, difficulty, "Join");
    return g_origJoin(hostIp, musicId, effective, arg3, arg4, methodInfo);
}

uint8_t hook_TryBeginNativeRecruit(
    int32_t musicId, int32_t difficulty, void* arg2, void* arg3, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, difficulty, "Recruit");
    return g_origRecruit(musicId, effective, arg2, arg3, methodInfo);
}

void* hook_CaptureSongSnapshot(
    void* self, int32_t musicId, int32_t difficulty, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, difficulty, "Snapshot");
    return g_origCaptureSnapshot(self, musicId, effective, methodInfo);
}

uint8_t hook_VerifyReadyChart(
    int32_t musicId, int32_t difficulty, void* arg2, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, difficulty, "Verify");
    return g_origVerifyReadyChart(musicId, effective, arg2, methodInfo);
}

void* hook_ReadCollabRelaySong(
    void* self, int32_t musicId, int32_t selectedDifficulty, const void* methodInfo) {
    int32_t effective = resolveEffectiveDifficulty(musicId, selectedDifficulty, "ReadSong");
    return g_origReadCollabRelaySong(self, musicId, effective, methodInfo);
}

void* getNativeMethodPointer(const MethodInfo* method) {
    return method ? *reinterpret_cast<void* const*>(method) : nullptr;
}

bool hookMethod(void* fnPtr, void* proxyPtr, void** origPtr, const char* label) {
    if (!fnPtr || (reinterpret_cast<uintptr_t>(fnPtr) & 3u) != 0) {
        LOGW("Invalid fnPtr for %s: %p", label, fnPtr);
        return false;
    }
    void* stub = g_sh.hook_func_addr(fnPtr, proxyPtr, origPtr);
    if (stub != nullptr) {
        LOGI("Hooked %s @ %p", label, fnPtr);
        return true;
    }
    int err = g_sh.get_errno();
    LOGE("Failed to hook %s @ %p: %d (%s)", label, fnPtr, err, g_sh.to_errmsg(err));
    return false;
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
            if (!name) continue;
            uint32_t pcnt = g_api.method_get_param_count(m);
            bool isInst = g_api.method_is_instance(m);
            void* fnPtr = getNativeMethodPointer(m);

            // Hook the 5-param target of TryBeginNativeDirectoryJoin; the 4-param
            // 12-byte wrapper thunk branches directly into it.
            if (std::strcmp(name, "TryBeginNativeDirectoryJoin") == 0 && !isInst && pcnt == 5 && !g_origJoin) {
                if (hookMethod(fnPtr, reinterpret_cast<void*>(&hook_TryBeginNativeDirectoryJoin),
                               reinterpret_cast<void**>(&g_origJoin),
                               "CollabRelayGameShell::TryBeginNativeDirectoryJoin(5)")) {
                    hookedCount++;
                }
            // Hook the 4-param target of TryBeginNativeRecruit; the 3-param 12-byte
            // wrapper thunk branches directly into it.
            } else if (std::strcmp(name, "TryBeginNativeRecruit") == 0 && !isInst && pcnt == 4 && !g_origRecruit) {
                if (hookMethod(fnPtr, reinterpret_cast<void*>(&hook_TryBeginNativeRecruit),
                               reinterpret_cast<void**>(&g_origRecruit),
                               "CollabRelayGameShell::TryBeginNativeRecruit(4)")) {
                    hookedCount++;
                }
            } else if (std::strcmp(name, "CaptureSongSnapshot") == 0 && isInst && pcnt == 2 && !g_origCaptureSnapshot) {
                if (hookMethod(fnPtr, reinterpret_cast<void*>(&hook_CaptureSongSnapshot),
                               reinterpret_cast<void**>(&g_origCaptureSnapshot),
                               "CollabRelayGameShell::CaptureSongSnapshot(2)")) {
                    hookedCount++;
                }
            } else if (std::strcmp(name, "VerifyReadyChart") == 0 && !isInst && pcnt == 3 && !g_origVerifyReadyChart) {
                if (hookMethod(fnPtr, reinterpret_cast<void*>(&hook_VerifyReadyChart),
                               reinterpret_cast<void**>(&g_origVerifyReadyChart),
                               "CollabRelayGameShell::VerifyReadyChart(3)")) {
                    hookedCount++;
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
            if (isInst && pcnt == 2 && !g_origReadCollabRelaySong) {
                if (hookMethod(fnPtr, reinterpret_cast<void*>(&hook_ReadCollabRelaySong),
                               reinterpret_cast<void**>(&g_origReadCollabRelaySong),
                               "ApplicationMU3::readCollabRelaySong(2)")) {
                    hookedCount++;
                }
            }
        }
    }

    g_hooksInstalled.store(hookedCount, std::memory_order_release);
    return hookedCount;
}

void* installerThread(void*) {
    setStatusPhase("init_shadowhook");
    if (!initShadowHookApi()) {
        return nullptr;
    }

    int shInit = g_sh.init(SHADOWHOOK_MODE_UNIQUE, false);
    if (shInit != 0) {
        const char* msg = g_sh.to_errmsg(shInit);
        LOGE("shadowhook_init failed: %d (%s)", shInit, msg ? msg : "unknown");
        setStatusPhase(std::string("err:shadowhook_init:") + std::to_string(shInit));
        return nullptr;
    }

    setStatusPhase("wait_il2cpp");
    Il2CppElf il2cppElf{};
    bool foundElf = false;
    for (int i = 0; i < 240; ++i) {
        if (findLoadedIl2CppElf(il2cppElf)) {
            foundElf = true;
            break;
        }
        usleep(250000);
    }
    if (!foundElf) {
        LOGE("Timed out waiting for libil2cpp.so via dl_iterate_phdr");
        setStatusPhase("err:timeout_libil2cpp");
        return nullptr;
    }

    if (!initIl2CppApi(il2cppElf)) {
        return nullptr;
    }

    // Safely poll s_Assemblies before calling il2cpp_domain_get() or thread_attach(),
    // because in IL2CPP v39 il2cpp_domain_get() crashes if invoked prior to il2cpp_init()
    // completing, whereas il2cpp_domain_get_assemblies() only reads the static vector.
    setStatusPhase("wait_assemblies");
    const Il2CppImage* assemblyCSharp = nullptr;
    const Il2CppImage* patchesRuntime = nullptr;
    size_t prevAsmCount = 0;
    for (int i = 0; i < 120; ++i) {
        size_t asmCount = 0;
        const Il2CppAssembly** assemblies = g_api.domain_get_assemblies(nullptr, &asmCount);
        bool stable = (assemblies != nullptr && asmCount > 0 && asmCount == prevAsmCount);
        prevAsmCount = asmCount;
        if (stable) {
            assemblyCSharp = findImage(nullptr, "Assembly-CSharp");
            patchesRuntime = findImage(nullptr, "SaGEKI.Patches.Runtime");
            if (assemblyCSharp && patchesRuntime) {
                break;
            }
        }
        usleep(500000);
    }

    if (!assemblyCSharp || !patchesRuntime) {
        LOGE("Timed out waiting for managed images (Assembly-CSharp=%p, SaGEKI.Patches.Runtime=%p)",
             assemblyCSharp, patchesRuntime);
        setStatusPhase("err:timeout_images");
        return nullptr;
    }

    setStatusPhase("wait_settle");
    usleep(1500000);

    Il2CppDomain* domain = g_api.domain_get();
    if (!domain) {
        LOGE("Il2CppDomain is null after settle");
        setStatusPhase("err:no_domain");
        return nullptr;
    }

    Il2CppThread* thread = g_api.thread_attach(domain);
    if (!thread) {
        LOGE("il2cpp_thread_attach failed");
        setStatusPhase("err:thread_attach");
        return nullptr;
    }

    resolveMusicMetadata(assemblyCSharp);
    int hooked = installHooks(assemblyCSharp, patchesRuntime);
    setStatusPhase(hooked > 0 ? "ready" : "err:no_hooks");
    LOGI("Lunatic relay installer finished -> %s", buildStatusString().c_str());

    g_api.thread_detach(thread);
    return nullptr;
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_io_sageki_rainbow_xposed_LunaticFixNative_nativeInstallAsync(JNIEnv* env, jclass, jstring shadowhookPath) {
    bool expected = false;
    if (!g_installStarted.compare_exchange_strong(expected, true, std::memory_order_acq_rel)) {
        return;
    }

    {
        std::lock_guard<std::mutex> lock(g_statusMutex);
        g_shadowhookPath.clear();
        if (shadowhookPath != nullptr) {
            const char* chars = env->GetStringUTFChars(shadowhookPath, nullptr);
            if (chars != nullptr) {
                g_shadowhookPath = chars;
                env->ReleaseStringUTFChars(shadowhookPath, chars);
            }
        }
        g_statusPhase = "starting";
    }

    pthread_t tid{};
    int rc = pthread_create(&tid, nullptr, installerThread, nullptr);
    if (rc == 0) {
        pthread_detach(tid);
    } else {
        g_installStarted.store(false, std::memory_order_release);
        setStatusPhase("err:pthread_create");
        LOGE("pthread_create failed: %d", rc);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_sageki_rainbow_xposed_LunaticFixNative_nativeGetStatus(JNIEnv* env, jclass) {
    std::string status = buildStatusString();
    return env->NewStringUTF(status.c_str());
}

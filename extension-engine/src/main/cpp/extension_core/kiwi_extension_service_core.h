#ifndef KIWI_EXTENSION_SERVICE_CORE_H
#define KIWI_EXTENSION_SERVICE_CORE_H

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>

namespace swift::extension {

/**
 * Native C++17 mirror of Chromium/Kiwi's `extensions::ExtensionService` core coordinator
 * in the browser process (`libswift_extension_core.so`).
 *
 * Tracks authoritative extension generation counters, enabled/disabled/quarantined
 * status, and performs synchronized browser-side cleanup across `KiwiScriptInjectionEngine`
 * and `KiwiDnrMatcher` whenever an extension is disabled or uninstalled.
 */
struct KiwiBrowserExtensionState {
    std::string extensionId;
    int32_t manifestVersion = 3;
    bool hasServiceWorker = false;
    bool enabled = true;
    int32_t generationId = 1;
};

class KiwiExtensionServiceCore {
public:
    static KiwiExtensionServiceCore& GetInstance();

    int32_t RegisterOrUpdateExtension(const std::string& extensionId,
                                      int32_t manifestVersion,
                                      bool hasServiceWorker,
                                      bool enabled);

    bool DisableExtensionImmediately(const std::string& extensionId);
    bool RemoveExtensionImmediately(const std::string& extensionId);

    int32_t GetGeneration(const std::string& extensionId) const;
    bool IsEnabled(const std::string& extensionId) const;
    std::string BuildStatusJson() const;

private:
    KiwiExtensionServiceCore() = default;
    ~KiwiExtensionServiceCore() = default;

    mutable std::mutex m_mutex;
    std::unordered_map<std::string, KiwiBrowserExtensionState> m_extensions;
};

} // namespace swift::extension

#endif // KIWI_EXTENSION_SERVICE_CORE_H

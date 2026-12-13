#ifndef ORION_KIWI_EXTENSION_API_DISPATCHER_H
#define ORION_KIWI_EXTENSION_API_DISPATCHER_H

#include <cstdint>
#include <string>

namespace orion::v8runtime {

struct KiwiApiDispatchOutcome {
    bool handledLocally = false;
    bool rejected = false;
    std::string resultJson;
    std::string errorMessage;
};

/**
 * Kiwi/Chromium-style C++ Extension API dispatcher for the isolated :v8worker process.
 * Performs payload/schema validation, canonical URL/platform fast-paths, and port
 * lifecycle tracking in native C++ before any call crosses JNI or Binder IPC.
 */
class KiwiExtensionApiDispatcher {
public:
    static constexpr size_t kMaxApiNameBytes = 128;
    static constexpr size_t kMaxPayloadBytes = 16 * 1024 * 1024;

    static KiwiApiDispatchOutcome Dispatch(const std::string& extensionId,
                                           int generationId,
                                           const std::string& apiName,
                                           const std::string& requestId,
                                           const std::string& payloadJson);

    static std::string BuildCanonicalExtensionUrl(const std::string& extensionId,
                                                  const std::string& rawPath);

    static std::string GetPlatformInfoJson();

    static uint64_t GetFastPathCount();
    static uint64_t GetRejectedCount();
    static uint64_t GetForwardedCount();
};

} // namespace orion::v8runtime

#endif // ORION_KIWI_EXTENSION_API_DISPATCHER_H

#ifndef KIWI_MESSAGE_ROUTER_H
#define KIWI_MESSAGE_ROUTER_H

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace orion::v8runtime {

/**
 * Native C++20 mirror of Chromium/Kiwi's `extensions::MessageService` inside
 * `:v8worker`. Tracks live `chrome.runtime.Port` channels with generation
 * validation and atomic cleanup on extension disable or worker restart.
 */
struct KiwiPortChannel {
    std::string channelId;
    std::string extensionId;
    int32_t generationId = 0;
    std::string portName;
    uint64_t openedAtMs = 0;
    uint64_t messagesRouted = 0;
    bool connected = true;
};

class KiwiMessageRouter {
public:
    static KiwiMessageRouter& GetInstance();

    bool OpenPort(const std::string& channelId,
                  const std::string& extensionId,
                  int32_t generationId,
                  const std::string& portName);

    bool ValidatePortMessage(const std::string& channelId,
                             const std::string& extensionId,
                             int32_t generationId);

    bool ClosePort(const std::string& channelId);

    std::vector<std::string> CloseAllPortsForExtension(const std::string& extensionId);
    void ClearAll();

    size_t ActivePortCount(const std::string& extensionId) const;
    size_t TotalActivePorts() const;

private:
    KiwiMessageRouter() = default;
    ~KiwiMessageRouter() = default;

    mutable std::mutex m_mutex;
    std::unordered_map<std::string, KiwiPortChannel> m_ports;
};

} // namespace orion::v8runtime

#endif // KIWI_MESSAGE_ROUTER_H

#include "kiwi_message_router.h"

#include <chrono>

namespace orion::v8runtime {

namespace {
uint64_t NowSteadyMs() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}
} // namespace

KiwiMessageRouter& KiwiMessageRouter::GetInstance() {
    static KiwiMessageRouter* instance = new KiwiMessageRouter();
    return *instance;
}

bool KiwiMessageRouter::OpenPort(const std::string& channelId,
                                 const std::string& extensionId,
                                 int32_t generationId,
                                 const std::string& portName) {
    if (channelId.empty() || extensionId.empty() || generationId <= 0) return false;
    std::lock_guard<std::mutex> lock(m_mutex);
    KiwiPortChannel ch;
    ch.channelId = channelId;
    ch.extensionId = extensionId;
    ch.generationId = generationId;
    ch.portName = portName;
    ch.openedAtMs = NowSteadyMs();
    ch.messagesRouted = 0;
    ch.connected = true;
    m_ports[channelId] = std::move(ch);
    return true;
}

bool KiwiMessageRouter::ValidatePortMessage(const std::string& channelId,
                                            const std::string& extensionId,
                                            int32_t generationId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_ports.find(channelId);
    if (it == m_ports.end() || !it->second.connected) return false;
    if (it->second.extensionId != extensionId) return false;
    if (generationId > 0 && it->second.generationId != generationId) return false;
    it->second.messagesRouted += 1;
    return true;
}

bool KiwiMessageRouter::ClosePort(const std::string& channelId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    return m_ports.erase(channelId) > 0;
}

std::vector<std::string> KiwiMessageRouter::CloseAllPortsForExtension(const std::string& extensionId) {
    std::vector<std::string> closed;
    std::lock_guard<std::mutex> lock(m_mutex);
    for (auto it = m_ports.begin(); it != m_ports.end();) {
        if (it->second.extensionId == extensionId) {
            closed.push_back(it->first);
            it = m_ports.erase(it);
        } else {
            ++it;
        }
    }
    return closed;
}

void KiwiMessageRouter::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_ports.clear();
}

size_t KiwiMessageRouter::ActivePortCount(const std::string& extensionId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    size_t count = 0;
    for (const auto& kv : m_ports) {
        if (kv.second.connected && kv.second.extensionId == extensionId) {
            ++count;
        }
    }
    return count;
}

size_t KiwiMessageRouter::TotalActivePorts() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    return m_ports.size();
}

} // namespace orion::v8runtime

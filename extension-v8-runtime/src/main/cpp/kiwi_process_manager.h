#ifndef KIWI_PROCESS_MANAGER_H
#define KIWI_PROCESS_MANAGER_H

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>

namespace orion::v8runtime {

/**
 * Native C++20 mirror of Chromium/Kiwi's `extensions::ProcessManager` inside
 * the isolated `:v8worker` OS extension host process.
 *
 * Responsibilities:
 *  - Installs the C11 POSIX crash-signal guard (`kiwi_os_signal_guard.c`) for `:v8worker`.
 *  - Computes adaptive 32-bit/64-bit mobile V8 heap budgets from `/proc/meminfo`.
 *  - Runs a native C++ CPU execution watchdog thread that automatically invokes
 *    `V8IsolateManager::TerminateWorkerExecution()` on runaway extension scripts.
 *  - Coordinates atomic teardown across `V8IsolateManager`, `KiwiExtensionRegistry`,
 *    `KiwiUrlLoaderFactory`, `KiwiServiceWorkerTaskQueue`, and `KiwiMessageRouter`
 *    whenever an extension is disabled, uninstalled, or crashes.
 */
class KiwiProcessManager {
public:
    static KiwiProcessManager& GetInstance();

    void InitializeProcessHost(const std::string& crashBreadcrumbPath);
    void ShutdownProcessHost();

    int32_t ResolveAdaptiveHeapLimitMb(int32_t requestedMb) const;

    // Scoped CPU watchdog lease acquired around every V8 JS execution entry point.
    uint64_t BeginExecutionWatchdog(const std::string& extensionId,
                                    int32_t generationId,
                                    const char* stage,
                                    uint64_t timeoutMs);
    void EndExecutionWatchdog(uint64_t leaseId);

    // Coordinates full Chromium-style immediate teardown on extension disable/uninstall.
    bool TeardownExtensionImmediately(const std::string& extensionId, bool markDisabled);

    // Low-memory pressure sweep across all running isolates inside `:v8worker`.
    void HandleSystemMemoryPressure();

    std::string GetLastCrashBreadcrumb() const;
    bool ClearCrashBreadcrumb();
    std::string BuildProcessTelemetryJson() const;

private:
    KiwiProcessManager() = default;
    ~KiwiProcessManager() = default;

    struct ActiveLease {
        uint64_t leaseId = 0;
        std::string extensionId;
        int32_t generationId = 0;
        uint64_t deadlineMs = 0;
        bool terminated = false;
    };

    void WatchdogLoop();
    static uint64_t NowMs();
    static uint64_t ReadSystemTotalRamMb();

    std::atomic<bool> m_initialized{false};
    std::atomic<bool> m_watchdogRunning{false};
    std::atomic<uint64_t> m_nextLeaseId{1};
    std::atomic<uint64_t> m_watchdogTerminations{0};

    std::mutex m_watchdogMutex;
    std::condition_variable m_watchdogCv;
    std::unordered_map<uint64_t, ActiveLease> m_activeLeases;
    std::thread m_watchdogThread;
};

/** RAII guard pairing CPU watchdog lease + C11 POSIX crash-signal breadcrumb context. */
class ScopedKiwiExecutionGuard {
public:
    ScopedKiwiExecutionGuard(const std::string& extensionId,
                             int32_t generationId,
                             const char* stage,
                             uint64_t timeoutMs = 15000ULL);
    ~ScopedKiwiExecutionGuard();

    ScopedKiwiExecutionGuard(const ScopedKiwiExecutionGuard&) = delete;
    ScopedKiwiExecutionGuard& operator=(const ScopedKiwiExecutionGuard&) = delete;

private:
    uint64_t m_leaseId = 0;
};

} // namespace orion::v8runtime

#endif // KIWI_PROCESS_MANAGER_H

#ifndef KIWI_URL_LOADER_FACTORY_H
#define KIWI_URL_LOADER_FACTORY_H

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>

namespace orion::v8runtime {

/**
 * Native C++20 mirror of Chromium/Kiwi's `extensions::ExtensionURLLoaderFactory`.
 *
 * Streams extension JS, ES modules, JSON, CSS, HTML, and WASM directly from disk
 * inside the isolated `:v8worker` OS process — with ZERO size threshold (whether
 * 1 KB, 0.5 MB, 1 MB, or 16 MB, files are loaded directly by native POSIX/mmap I/O
 * and never serialized across Binder IPC or allocated as JVM Strings).
 */
struct KiwiLoadedAsset {
    std::string canonicalRelativePath;
    std::string canonicalDiskPath;
    std::string mimeType;
    std::string bytes;
    uint64_t fileSizeBytes = 0;
    bool usedMmap = false;
};

class KiwiUrlLoaderFactory {
public:
    static constexpr uint64_t kMaxScriptBytes = 24ULL * 1024ULL * 1024ULL;
    static constexpr uint64_t kMaxAssetBytes = 32ULL * 1024ULL * 1024ULL;
    static constexpr uint64_t kMmapThresholdBytes = 64ULL * 1024ULL;

    static KiwiUrlLoaderFactory& GetInstance();

    void RegisterExtensionRoot(const std::string& extensionId, const std::string& rootPath);
    void UnregisterExtensionRoot(const std::string& extensionId);
    void ClearAll();

    std::string GetExtensionRoot(const std::string& extensionId) const;

    /**
     * Resolves a relative path, `chrome-extension://<id>/...`, or `swift-extension://<id>/...`
     * against the extension's registered canonical root directory, enforcing strict
     * canonical path containment (blocks `..` traversal and symlink escapes).
     */
    bool ResolveContainedPath(const std::string& extensionRootPath,
                              const std::string& rawRelativeOrUrl,
                              std::string& outCanonicalRel,
                              std::string& outCanonicalDisk,
                              std::string* outError) const;

    /**
     * Resolves an extension script/module path, probing extensionless specifiers
     * (`.js`, `.mjs`, `/index.js`, `/index.mjs`) when exact lookup does not exist.
     */
    bool ResolveModuleCandidate(const std::string& extensionRootPath,
                                const std::string& rawRelativeOrUrl,
                                std::string& outCanonicalRel,
                                std::string& outCanonicalDisk,
                                std::string* outError) const;

    /**
     * Loads a `.js`/`.mjs`/`.cjs` script directly from disk via POSIX `mmap` (>= 64 KB)
     * or chunked `pread` (< 64 KB) with strict extension-root containment.
     */
    bool LoadScriptFromRoot(const std::string& extensionId,
                            const std::string& extensionRootPath,
                            const std::string& relativeOrUrl,
                            std::string& outSource,
                            uint64_t maxBytes,
                            std::string* outError) const;

    /**
     * Loads any extension-packaged resource (`.js`, `.mjs`, `.json`, `.wasm`, `.css`, `.html`, etc.)
     * directly from disk with MIME type resolution.
     */
    bool LoadAsset(const std::string& extensionId,
                   const std::string& relativeOrUrl,
                   KiwiLoadedAsset& outAsset,
                   uint64_t maxBytes,
                   std::string* outError) const;

    static std::string CanonicalizeRelativePath(const std::string& rawPath);
    static std::string ResolveRelativeSpecifier(const std::string& referrerPath,
                                                const std::string& specifier);
    static std::string DetectMimeType(const std::string& path);

private:
    KiwiUrlLoaderFactory() = default;
    ~KiwiUrlLoaderFactory() = default;

    bool ReadFileDirectPosix(const std::string& diskPath,
                             uint64_t maxBytes,
                             std::string& outBytes,
                             uint64_t* outFileSize,
                             bool* outUsedMmap,
                             std::string* outError) const;

    mutable std::mutex m_mutex;
    std::unordered_map<std::string, std::string> m_roots;
};

} // namespace orion::v8runtime

#endif // KIWI_URL_LOADER_FACTORY_H

#include "kiwi_url_loader_factory.h"
#include "kiwi_extension_registry.h"

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace orion::v8runtime {

namespace {

std::string ToLowerAscii(std::string s) {
    for (char& ch : s) {
        ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    }
    return s;
}

std::string StripExtensionSchemeAndQuery(const std::string& input) {
    std::string s = input;
    // Strip query and hash fragments
    size_t cut = s.find_first_of("?#");
    if (cut != std::string::npos) {
        s.erase(cut);
    }
    // Strip chrome-extension://<id>/ or swift-extension://<id>/ or moz-extension://<id>/
    const std::string lower = ToLowerAscii(s);
    const char* prefixes[] = {
        "chrome-extension://",
        "swift-extension://",
        "moz-extension://"
    };
    for (const char* prefix : prefixes) {
        const size_t plen = std::strlen(prefix);
        if (lower.rfind(prefix, 0) == 0) {
            size_t slash = s.find('/', plen);
            if (slash != std::string::npos) {
                s = s.substr(slash + 1);
            } else {
                s.clear();
            }
            break;
        }
    }
    return s;
}

class ScopedFd {
public:
    explicit ScopedFd(int fd) : m_fd(fd) {}
    ~ScopedFd() {
        if (m_fd >= 0) ::close(m_fd);
    }
    int get() const { return m_fd; }
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
private:
    int m_fd = -1;
};

} // namespace

KiwiUrlLoaderFactory& KiwiUrlLoaderFactory::GetInstance() {
    static KiwiUrlLoaderFactory* instance = new KiwiUrlLoaderFactory();
    return *instance;
}

void KiwiUrlLoaderFactory::RegisterExtensionRoot(const std::string& extensionId,
                                                 const std::string& rootPath) {
    if (extensionId.empty() || rootPath.empty()) return;
    std::lock_guard<std::mutex> lock(m_mutex);
    m_roots[extensionId] = rootPath;
}

void KiwiUrlLoaderFactory::UnregisterExtensionRoot(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_roots.erase(extensionId);
}

void KiwiUrlLoaderFactory::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_roots.clear();
}

std::string KiwiUrlLoaderFactory::GetExtensionRoot(const std::string& extensionId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_roots.find(extensionId);
    return it == m_roots.end() ? std::string() : it->second;
}

std::string KiwiUrlLoaderFactory::CanonicalizeRelativePath(const std::string& rawPath) {
    std::string cleaned = StripExtensionSchemeAndQuery(rawPath);
    std::replace(cleaned.begin(), cleaned.end(), '\\', '/');
    std::vector<std::string> segments;
    size_t start = 0;
    while (start <= cleaned.size()) {
        size_t slash = cleaned.find('/', start);
        std::string part = (slash == std::string::npos)
                               ? cleaned.substr(start)
                               : cleaned.substr(start, slash - start);
        if (!part.empty() && part != ".") {
            if (part == "..") {
                if (segments.empty()) {
                    // Attempted traversal above extension root — reject cleanly.
                    return "";
                }
                segments.pop_back();
            } else {
                segments.push_back(std::move(part));
            }
        }
        if (slash == std::string::npos) break;
        start = slash + 1;
    }

    std::string result;
    for (size_t i = 0; i < segments.size(); ++i) {
        if (i > 0) result.push_back('/');
        result += segments[i];
    }
    return result;
}

std::string KiwiUrlLoaderFactory::ResolveRelativeSpecifier(const std::string& referrerPath,
                                                           const std::string& specifier) {
    if (specifier.empty()) return "";
    const std::string lower = ToLowerAscii(specifier);
    if (lower.rfind("chrome-extension://", 0) == 0 ||
        lower.rfind("swift-extension://", 0) == 0 ||
        lower.rfind("moz-extension://", 0) == 0) {
        return CanonicalizeRelativePath(specifier);
    }
    if (!specifier.empty() && specifier[0] == '/') {
        return CanonicalizeRelativePath(specifier);
    }
    std::string baseDir;
    const std::string canonicalRef = CanonicalizeRelativePath(referrerPath);
    size_t lastSlash = canonicalRef.find_last_of('/');
    if (lastSlash != std::string::npos) {
        baseDir = canonicalRef.substr(0, lastSlash + 1);
    }
    return CanonicalizeRelativePath(baseDir + specifier);
}

std::string KiwiUrlLoaderFactory::DetectMimeType(const std::string& path) {
    const std::string lower = ToLowerAscii(path);
    auto endsWith = [&](const char* suffix) {
        const size_t slen = std::strlen(suffix);
        return lower.size() >= slen && lower.compare(lower.size() - slen, slen, suffix) == 0;
    };
    if (endsWith(".js") || endsWith(".mjs") || endsWith(".cjs")) return "application/javascript";
    if (endsWith(".json")) return "application/json";
    if (endsWith(".wasm")) return "application/wasm";
    if (endsWith(".css")) return "text/css";
    if (endsWith(".html") || endsWith(".htm")) return "text/html";
    if (endsWith(".svg")) return "image/svg+xml";
    if (endsWith(".png")) return "image/png";
    if (endsWith(".webp")) return "image/webp";
    if (endsWith(".txt")) return "text/plain";
    return "application/octet-stream";
}

bool KiwiUrlLoaderFactory::ResolveContainedPath(const std::string& extensionRootPath,
                                                const std::string& rawRelativeOrUrl,
                                                std::string& outCanonicalRel,
                                                std::string& outCanonicalDisk,
                                                std::string* outError) const {
    if (extensionRootPath.empty()) {
        if (outError) *outError = "extension root is unavailable";
        return false;
    }
    const std::string canonicalRel = CanonicalizeRelativePath(rawRelativeOrUrl);
    if (canonicalRel.empty()) {
        if (outError) *outError = "invalid or traversing relative path";
        return false;
    }

    namespace fs = std::filesystem;
    std::error_code ec;
    const fs::path root = fs::weakly_canonical(fs::path(extensionRootPath), ec);
    if (ec || root.empty()) {
        if (outError) *outError = "extension root resolve failed";
        return false;
    }

    const std::string rootText = root.generic_string();
    fs::path candidate = root / fs::path(canonicalRel);
    std::string effectiveRel = canonicalRel;

    if (!fs::is_regular_file(candidate, ec) || ec) {
        // Fallback for case-sensitive Android filesystems when extension manifests or bundles
        // reference segments whose casing differs from disk entries packaged on macOS/Windows.
        ec.clear();
        fs::path walked = root;
        std::string rebuiltRel;
        std::vector<std::string> segments;
        size_t pos = 0;
        while (pos <= canonicalRel.size()) {
            size_t slash = canonicalRel.find('/', pos);
            std::string seg = (slash == std::string::npos)
                ? canonicalRel.substr(pos)
                : canonicalRel.substr(pos, slash - pos);
            if (!seg.empty()) segments.push_back(std::move(seg));
            if (slash == std::string::npos) break;
            pos = slash + 1;
        }
        bool matchedAll = !segments.empty();
        for (size_t idx = 0; idx < segments.size(); ++idx) {
            const std::string& seg = segments[idx];
            fs::path directSeg = walked / seg;
            if (fs::exists(directSeg, ec) && !ec) {
                walked = directSeg;
                if (!rebuiltRel.empty()) rebuiltRel.push_back('/');
                rebuiltRel += seg;
                continue;
            }
            ec.clear();
            const std::string lowerSeg = ToLowerAscii(seg);
            std::string matchedName;
            for (const auto& entry : fs::directory_iterator(walked, ec)) {
                if (ec) break;
                const std::string entryName = entry.path().filename().string();
                if (ToLowerAscii(entryName) == lowerSeg) {
                    matchedName = entryName;
                    break;
                }
            }
            if (matchedName.empty()) {
                matchedAll = false;
                break;
            }
            walked /= matchedName;
            if (!rebuiltRel.empty()) rebuiltRel.push_back('/');
            rebuiltRel += matchedName;
        }
        if (matchedAll) {
            candidate = walked;
            effectiveRel = rebuiltRel;
        }
    }

    ec.clear();
    const fs::path target = fs::weakly_canonical(candidate, ec);
    if (ec || target.empty()) {
        if (outError) *outError = "target file not found";
        return false;
    }

    const std::string targetText = target.generic_string();
    if (targetText != rootText && targetText.rfind(rootText + "/", 0) != 0) {
        if (outError) *outError = "path escapes extension root";
        return false;
    }

    ec.clear();
    if (!fs::is_regular_file(target, ec) || ec) {
        if (outError) *outError = "target is not a regular file";
        return false;
    }

    outCanonicalRel = effectiveRel;
    outCanonicalDisk = target.string();
    return true;
}

bool KiwiUrlLoaderFactory::ResolveModuleCandidate(const std::string& extensionRootPath,
                                                  const std::string& rawRelativeOrUrl,
                                                  std::string& outCanonicalRel,
                                                  std::string& outCanonicalDisk,
                                                  std::string* outError) const {
    if (ResolveContainedPath(extensionRootPath, rawRelativeOrUrl, outCanonicalRel, outCanonicalDisk, outError)) {
        return true;
    }
    const std::string base = CanonicalizeRelativePath(rawRelativeOrUrl);
    if (base.empty()) return false;
    const std::string lower = ToLowerAscii(base);
    auto hasKnownExt = [&](const char* ext) {
        const size_t elen = std::strlen(ext);
        return lower.size() >= elen && lower.compare(lower.size() - elen, elen, ext) == 0;
    };
    if (hasKnownExt(".js") || hasKnownExt(".mjs") || hasKnownExt(".cjs") || hasKnownExt(".json")) {
        return false;
    }
    const char* suffixes[] = {".js", ".mjs", "/index.js", "/index.mjs"};
    for (const char* suffix : suffixes) {
        if (ResolveContainedPath(extensionRootPath, base + suffix, outCanonicalRel, outCanonicalDisk, nullptr)) {
            if (outError) outError->clear();
            return true;
        }
    }
    return false;
}

bool KiwiUrlLoaderFactory::ReadFileDirectPosix(const std::string& diskPath,
                                               uint64_t maxBytes,
                                               std::string& outBytes,
                                               uint64_t* outFileSize,
                                               bool* outUsedMmap,
                                               std::string* outError) const {
    ScopedFd fd(::open(diskPath.c_str(), O_RDONLY | O_CLOEXEC));
    if (fd.get() < 0) {
        if (outError) *outError = std::string("open failed: ") + std::strerror(errno);
        return false;
    }

    struct stat st;
    if (::fstat(fd.get(), &st) != 0) {
        if (outError) *outError = std::string("fstat failed: ") + std::strerror(errno);
        return false;
    }
    if (!S_ISREG(st.st_mode)) {
        if (outError) *outError = "file is not a regular file";
        return false;
    }
    if (st.st_size < 0) {
        if (outError) *outError = "negative file size";
        return false;
    }

    const uint64_t fileSize = static_cast<uint64_t>(st.st_size);
    if (fileSize > maxBytes) {
        if (outError) *outError = "file exceeds native loader size budget";
        return false;
    }
    if (outFileSize) *outFileSize = fileSize;
    if (outUsedMmap) *outUsedMmap = false;

    outBytes.clear();
    if (fileSize == 0) {
        return true;
    }

    // Use mmap for files >= 64 KB to stream directly from OS page cache with minimal syscalls.
    if (fileSize >= kMmapThresholdBytes) {
        void* mapped = ::mmap(nullptr, static_cast<size_t>(fileSize), PROT_READ, MAP_PRIVATE, fd.get(), 0);
        if (mapped != MAP_FAILED) {
            (void)::madvise(mapped, static_cast<size_t>(fileSize), MADV_SEQUENTIAL);
            outBytes.assign(static_cast<const char*>(mapped), static_cast<size_t>(fileSize));
            ::munmap(mapped, static_cast<size_t>(fileSize));
            if (outUsedMmap) *outUsedMmap = true;
            return true;
        }
    }

    // Direct chunked pread for small files (< 64 KB) or mmap fallback.
    outBytes.resize(static_cast<size_t>(fileSize));
    size_t offset = 0;
    while (offset < static_cast<size_t>(fileSize)) {
        ssize_t n = ::pread(fd.get(),
                            &outBytes[offset],
                            static_cast<size_t>(fileSize) - offset,
                            static_cast<off_t>(offset));
        if (n > 0) {
            offset += static_cast<size_t>(n);
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            outBytes.clear();
            if (outError) *outError = "short read while streaming file from disk";
            return false;
        }
    }
    return true;
}

bool KiwiUrlLoaderFactory::LoadScriptFromRoot(const std::string& extensionId,
                                              const std::string& extensionRootPath,
                                              const std::string& relativeOrUrl,
                                              std::string& outSource,
                                              uint64_t maxBytes,
                                              std::string* outError) const {
    std::string canonicalRel;
    std::string canonicalDisk;
    if (!ResolveContainedPath(extensionRootPath, relativeOrUrl, canonicalRel, canonicalDisk, outError)) {
        return false;
    }

    const std::string lowerDisk = ToLowerAscii(canonicalDisk);
    auto endsWith = [&](const char* suffix) {
        const size_t slen = std::strlen(suffix);
        return lowerDisk.size() >= slen &&
               lowerDisk.compare(lowerDisk.size() - slen, slen, suffix) == 0;
    };
    if (!endsWith(".js") && !endsWith(".mjs") && !endsWith(".cjs")) {
        if (outError) *outError = "only .js/.mjs/.cjs scripts are allowed";
        return false;
    }

    uint64_t fileSize = 0;
    bool usedMmap = false;
    if (!ReadFileDirectPosix(canonicalDisk, maxBytes, outSource, &fileSize, &usedMmap, outError)) {
        return false;
    }
    if (!extensionId.empty()) {
        KiwiExtensionRegistry::GetInstance().RecordDiskStream(extensionId, fileSize);
    }
    return true;
}

bool KiwiUrlLoaderFactory::LoadAsset(const std::string& extensionId,
                                     const std::string& relativeOrUrl,
                                     KiwiLoadedAsset& outAsset,
                                     uint64_t maxBytes,
                                     std::string* outError) const {
    const std::string rootPath = GetExtensionRoot(extensionId);
    if (rootPath.empty()) {
        if (outError) *outError = "extension root not registered in native URL loader";
        return false;
    }
    if (!ResolveContainedPath(rootPath,
                              relativeOrUrl,
                              outAsset.canonicalRelativePath,
                              outAsset.canonicalDiskPath,
                              outError)) {
        return false;
    }
    outAsset.mimeType = DetectMimeType(outAsset.canonicalDiskPath);
    if (!ReadFileDirectPosix(outAsset.canonicalDiskPath,
                             maxBytes,
                             outAsset.bytes,
                             &outAsset.fileSizeBytes,
                             &outAsset.usedMmap,
                             outError)) {
        return false;
    }
    KiwiExtensionRegistry::GetInstance().RecordDiskStream(extensionId, outAsset.fileSizeBytes);
    return true;
}

} // namespace orion::v8runtime

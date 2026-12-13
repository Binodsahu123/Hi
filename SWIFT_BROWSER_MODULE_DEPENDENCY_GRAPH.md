# Swift Browser — Module Dependency Graph & Ownership Map

---

## 1. Verified Gradle Module Dependency Matrix (`build.gradle.kts`)

Edges verified verbatim from all 41 module `build.gradle.kts` files (note: `:app` aggregates every other library module).

```mermaid
flowchart TD
    APP[":app"]
    UIC[":ui-core"]
    BE[":browser-engine"]
    TE[":tab-engine"]
    ADR[":adblock-rust-engine"]
    SE[":search-engine"]
    SET[":settings-engine"]
    EXT[":extension-engine"]
    V8[":extension-v8-runtime"]
    PM[":private-mode-engine"]
    PS[":private-storage-engine"]
    SEC[":security-engine"]
    PERM[":permission-engine"]
    AUD[":audio-engine"]
    VID[":video-engine"]
    NOTIF[":notification-engine"]
    DL[":download-engine"]
    DLUI[":download-ui-engine"]
    HIST[":history-engine"]
    BM[":bookmark-engine"]
    DT[":desktop-engine"]
    DEV[":developer-tools-engine"]
    CK[":cookie-engine"]
    TR[":translate-engine"]
    AI[":ai-engine"]
    NEWS[":news-engine"]
    PW[":password-engine"]
    RDR[":reader-engine"]
    WS[":web-studio"]
    DB[":database-core"]
    NET[":network-core"]
    AC[":analytics-core"]
    NS[":network-stats-engine"]
    VPN[":vpn-engine"]
    IMG[":image-engine"]
    BKP[":backup-engine"]
    PRIVSTUB[":privacy-shield-engine"]

    APP --> BE
    APP --> UIC
    APP --> TE
    APP --> ADR
    APP --> EXT
    APP --> PM
    APP --> SET
    APP --> SEC
    APP --> AUD
    APP --> VID
    APP --> DL
    APP --> DLUI

    UIC --> BE

    BE --> TE
    BE --> ADR
    BE --> SE
    BE --> EXT
    BE --> PM
    BE --> SEC
    BE --> PERM
    BE --> SET
    BE --> DT
    BE --> DEV
    BE --> CK
    BE --> AUD
    BE --> VID
    BE --> NOTIF
    BE --> DL
    BE --> DLUI
    BE --> HIST
    BE --> BM
    BE --> TR
    BE --> AI
    BE --> NEWS
    BE --> PW
    BE --> RDR
    BE --> WS
    BE --> DB
    BE --> NET
    BE --> AC
    BE --> NS
    BE --> BKP
    BE --> PRIVSTUB
    BE --> VPN

    EXT --> TE
    EXT --> V8
    EXT --> DEV
    EXT --> PERM
    EXT --> CK
    EXT --> DT
    EXT --> BM
    EXT --> HIST
    EXT --> DL
    EXT --> NOTIF
    EXT --> SEC
    EXT --> DB

    PM --> TE
    PM --> PERM
    PM --> CK
    PM --> HIST
    PM --> DL
    PM --> NOTIF
    PM --> EXT
    PM --> AC

    SET --> ADR
    SET --> DB
    SET --> PW
    SET --> CK
    SET --> VID
    SET --> PERM

    ADR --> DB
    SE --> DB
    SE --> NET
    SEC --> NET
    TE --> TE
    DL --> DB
    DL --> PERM
    DLUI --> DL
    DLUI --> DB
    DLUI --> AUD
    DLUI --> VID
    VID --> AUD
    VID --> NOTIF
    AUD --> NOTIF
    AUD --> PERM
    AUD --> CK
    AUD --> DT
    NOTIF --> DL
    NOTIF --> PERM
    PERM --> AC
    PERM --> DB
    AI --> TR
    AI --> DB
    AI --> CK
    AI --> DT
    TR --> NET
    TR --> DB
    NEWS --> DB
    NEWS --> NET
    BM --> DB
    HIST --> DB
    PW --> DB
    WS --> DB
    WS --> DT
    NS --> AC
```

---

## 2. Exact Direct Dependencies per Non-Leaf Library Module

| Module | Direct `project(":...")` Dependencies |
|---|---|
| `:tab-engine` | *(Zero module dependencies — pure core domain/state engine)* |
| `:database-core`, `:network-core`, `:analytics-core`, `:cookie-engine`, `:desktop-engine`, `:developer-tools-engine`, `:extension-v8-runtime`, `:privacy-shield-engine`, `:private-storage-engine`, `:reader-engine`, `:vpn-engine`, `:image-engine`, `:backup-engine`, `:antivirus-engine`, `:battery-saver-engine`, `:data-saver-engine`, `:weather-engine` | *(Zero module dependencies)* |
| `:adblock-rust-engine` | `:database-core` |
| `:bookmark-engine` | `:database-core` |
| `:history-engine` | `:database-core` |
| `:password-engine` | `:database-core` |
| `:security-engine` | `:network-core` |
| `:network-stats-engine` | `:analytics-core` |
| `:search-engine` | `:database-core`, `:network-core` |
| `:news-engine` | `:database-core`, `:network-core` |
| `:translate-engine` | `:network-core`, `:database-core` |
| `:permission-engine` | `:analytics-core`, `:database-core` |
| `:download-engine` | `:database-core`, `:permission-engine` |
| `:notification-engine` | `:download-engine`, `:permission-engine` |
| `:audio-engine` | `:notification-engine`, `:permission-engine`, `:cookie-engine`, `:desktop-engine` |
| `:video-engine` | `:notification-engine`, `:audio-engine` |
| `:download-ui-engine` | `:database-core`, `:download-engine`, `:audio-engine`, `:video-engine` |
| `:ai-engine` | `:translate-engine`, `:database-core`, `:cookie-engine`, `:desktop-engine` |
| `:web-studio` | `:database-core`, `:desktop-engine` |
| `:settings-engine` | `:adblock-rust-engine`, `:database-core`, `:password-engine`, `:cookie-engine`, `:video-engine`, `:permission-engine` |
| `:extension-engine` | `:developer-tools-engine`, `:extension-v8-runtime`, `:permission-engine`, `:cookie-engine`, `:desktop-engine`, `:tab-engine`, `:bookmark-engine`, `:history-engine`, `:download-engine`, `:notification-engine`, `:security-engine`, `:database-core` |
| `:private-mode-engine` | `:permission-engine`, `:cookie-engine`, `:tab-engine`, `:history-engine`, `:download-engine`, `:notification-engine`, `:extension-engine`, `:analytics-core` |
| `:browser-engine` | `:developer-tools-engine`, `:adblock-rust-engine`, `:desktop-engine`, `:tab-engine`, `:search-engine`, `:download-engine`, `:bookmark-engine`, `:history-engine`, `:translate-engine`, `:reader-engine`, `:ai-engine`, `:news-engine`, `:security-engine`, `:privacy-shield-engine`, `:settings-engine`, `:permission-engine`, `:password-engine`, `:notification-engine`, `:backup-engine`, `:network-stats-engine`, `:extension-engine`, `:network-core`, `:analytics-core`, `:download-ui-engine`, `:database-core`, `:cookie-engine`, `:video-engine`, `:audio-engine`, `:vpn-engine`, `:private-mode-engine`, `:web-studio` |
| `:ui-core` | `:browser-engine` |

---

## 3. Architectural Boundary Rules Verified

1. **Directed Acyclic Graph (DAG) check**: Zero circular Gradle module dependencies exist. `:tab-engine` sits at the root with zero internal project dependencies.
2. **Boundary constraint for fixes**:
   - `:tab-engine` cannot and must not import `:browser-engine`, `:adblock-rust-engine`, or `:extension-engine`. Any popup/parent-tab metadata must live as clean fields/parameters on `TabModel` / `TabEngineApi` (`parentTabId: String?`).
   - `:adblock-rust-engine` cannot import `:browser-engine` or `:tab-engine`. Cross-module popup attribution passes explicit `tabId` strings into `AdBlockWebViewHook`.
   - `:browser-engine` is the sole orchestrator connecting `BrowserScreen`, `BrowserViewModel`, `BrowserWebViewController`, `WebViewCoreCallbackEngine`, `TabEngine`, `AdBlockWebViewHook`, and `ExtensionEngineApi`.
   - All fixes for Bugs A, B, and C obey this DAG without introducing any new module dependencies or cycles.

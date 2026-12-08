# Repository 工程規則

- 以 Android 12（API 31）為最低版本，優先採用 Android 公開 API。使用 Kotlin、Compose、Coroutines 和 StateFlow。語音由 WebRTC 與 Opus 處理。
- 系統使用使用者既有 Android 手機與安全帽藍牙耳機。相容性工作須維持免 Root、免刷韌體、免額外硬體與跨品牌。第一階段包含電話通話音訊的診斷。
- 將手機與耳機之間的音訊路由、手機間的網路承載、房間成員管理維持為獨立責任。未獲官方介面或實測證據的耳機原生能力保持不可選用。
- 變更連線路徑時確認麥克風與服務資源的生命週期、重試冪等性、加入上限、訊號驗證和收音迴圈防護。房間密鑰、TURN 憑證、熱點密碼、SDP、原始音訊須避免進入版本控制或常態日誌。
- 專案維護需同步更新 README.md、AGENTS.md、.gitignore 和套件設定。Node 訊號中繼在 signaling/ 維護 package.json 與 package-lock.json。Git 內的文字統一用 UTF-8、LF 及檔尾換行。Windows Gradle 啟動器於 checkout 轉成 CRLF。
- 每次完成變更後重讀差異並整理程式碼。刪除確認沒有用途的程式碼，保留有呼叫者或相容性用途的行為，整理後重新跑相關檢查。
- 每次提交前在 Repository 根目錄跑 `./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest`。在 signaling/ 跑 `npm ci`、`npm run format` 及 `npm run check`。檢查 `git diff --cached --check` 並確認 Git 內沒有 CRLF 或混合換行。
- 使用分支與 PR 交付，main 由分支保護及 CI 檢查守住。保持 Dependabot 的 Gradle、npm、GitHub Actions、Docker 與 Docker Compose 更新設定。未獲擁有人指示前不自行合併。
- 變更房間狀態或成員資料時，驗證純藍牙、網路橋接、重複封包與舊版封包的相容性。
- 媒體與斷線修復需檢查收音序號、播放溢位與已驗證藍牙鄰居的重試。實機音質與恢復時間應單獨記錄。
- 變更邀請碼需維持舊碼可讀性、房間衍生向量及加密驗證。免配對路徑仍需房間金鑰驗證與媒體加密。
- 藍牙候選裝置不可只依手機分類。驗證候選輪詢與配對、邀請驗證、範圍問題的提示，避免在常態日誌曝露裝置地址或邀請憑證。
- 除錯版使用獨立的 Android 套件識別碼。發佈前驗證 APK 簽章、識別碼、最低 SDK 及 ARM64，並標示真機安裝結果。
- UI 必須適應窄螢幕、寬螢幕、橫向和大型字體。PWA 依需求個別實作。
- 在 `PROJECT_STATE.md` 記錄實作與驗證範圍。在 `docs/hardware-matrix.csv` 以實測項目編號記錄手機、OS、耳機、韌體、音訊路由、網路和佐證。官方文件、工程推論、實體觀測與自動化結果應各自標示。

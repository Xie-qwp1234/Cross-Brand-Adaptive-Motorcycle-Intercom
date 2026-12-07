# 專案狀態

更新日期為 2026-12-06（Asia/Taipei）。工作區起始時無有效 Git checkout。現已將工作區的 `origin` 設為 GitHub 專案，並保留該專案的初始提交。 [GitHub Repository](https://github.com/Xie-qwp1234/Cross-Brand-Adaptive-Motorcycle-Intercom)

## 騎行房間迭代 · 0.4.0

- 加入手機對手機的加密 RFCOMM 語音承載，並以 WebRTC Data Channel 讓遠端和藍牙近端同時進入一個主機房間。
- 通話使用 Opus，主機逐人排除其自身音訊。加入者藍牙失敗時若有網路設定會轉至網路，之後定期測試並恢復藍牙。已配對裝置由加入者選擇；遠距端點須部署。
- 原有 Wi-Fi Direct、熱點和 WebRTC 音軌模式仍可由通訊模式選單進入。硬體驗收應優先覆蓋新騎行房間。新增以主機為根、最遠四跳的手機藍牙中繼。原廠 Mesh 互通與主機自動交接仍在研究範圍。

| 階段 | 現況 | 驗證狀態 |
| --- | --- | --- |
| 1 · 藍牙耳機、背景通話 | 音訊探針、通訊路由、音訊焦點、麥克風前景服務、鎖屏通知、音訊效果狀態 | 需比對實際耳機輸入／輸出、製造商差異和鎖屏續航 |
| 2 · WebRTC 雙人至四人 | Compose 通話入口、Opus、多人直接互連、WSS 訊號中繼、ICE、可設定 STUN／TURN、加密、品質監測 | JVM 與 Node 訊號測試，實機端到端通話與 NAT/TURN 待測；伺服器未部署 |
| 3 · Wi-Fi Direct、手機熱點 | 手機內訊號中繼、群組建立／搜尋／加入、Hotspot SSID／密碼、離線 WebRTC 設定 | JVM 離線訊號中繼測試；Android 無網路實機配對、候選端點和語音待測 |
| 4 · Aware、並行網路 | 功能與當前可用性偵測、單機 Aware 附加探針、Android 可見 Wi-Fi／行動網路快照 | Aware 探索、資料通道及跨承載並行封包測試尚待實作與實機驗證 |
| 5 · 原生耳機對講 | 研究 HFP、Universal Intercom、GATT、RFCOMM、原生 Mesh 與跨品牌音訊橋接限制 | 須依廠牌與韌體驗證手機音訊和原生對講能否同時運作；無原生控制入口 |
| 6 · 適應路由與重連 | 端點重連、備援選擇、品質視窗觸發切換、耳機斷開時重選音訊路由 | 路由策略單元測試；一致切換、切換中斷時間與手動重建本地群組待實測 |
| 7 · 手機多跳 Mesh | 根節點統一配發席位、藍牙多跳轉送、祖先路徑防循環與已配對路徑重試 | JVM 覆蓋 16 人席位及四跳路徑；三手機兩段 RF 鏈路及多跳語音仍待實測 |

## 自動化驗證

- Gradle Wrapper 完成 `assembleDebug`、`lintDebug` 與 `testDebugUnitTest`。Android Lint 無錯誤，仍有三則 AndroidX 依賴版本更新提示。
- Android JVM 12 項測試涵蓋藍牙中繼路徑、席位、控制訊框、房間加密、重播防護、Opus 封包、混音與手機內訊號中繼。Node.js 驗證騎行房間 16 個訊號連線、拒絕第 17 個連線，以及原有模式 4 個連線的上限。16 人實體語音仍待驗證。
- 延遲工具通過合成 WAV 的標記計算檢查。150 ms 恰等於門檻時，輸出為未低於門檻。合成樣本在工具輸出中標示為不具實體驗收資格。
- 除錯 APK 位於 `app/build/outputs/apk/debug/app-debug.apk`。APK 簽章、Android 12 最低版本與原生 ABI 經工具檢查。雲端工作區無已連接的 Android 手機或耳機可做執行與聲學驗證。

實體驗收狀態仍為待測。本地單向聲學延遲 <150 ms、網際網路單向聲學延遲 <300 ms、至少四人重疊雙向通話、鎖屏持續至少 60 分鐘，均須填入實測紀錄。見 [硬體相容性矩陣](docs/hardware-matrix.csv)。

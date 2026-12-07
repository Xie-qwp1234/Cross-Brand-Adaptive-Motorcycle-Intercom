# 騎行對講的營運服務

伺服器由 App 營運者統一管理。使用者安裝編入服務網址的 App 後，只需要建立房間或輸入邀請碼。

## 部署至公網

此套 Compose 設定在同一台 Linux 主機執行 Node 訊號、Caddy HTTPS 及 coturn。先把服務網域的 A 紀錄指向主機的公開 IPv4，並開放 TCP 80、443，TCP／UDP 3478，以及 UDP 49160–49671。NAT 主機也須轉送對應埠。以同一個 WSS 實例服務所有房間，因目前訊號房間保存在程序記憶體。

在此目錄複製 `example.env` 為 `.env`，填入真實網域及位址。`TURN_RELAY_IP` 是 Linux 主機本機介面 IPv4。主機直接持有公開 IP 時，`TURN_EXTERNAL_IP` 填該公開 IPv4。主機位於 NAT 後時填 `公開IPv4/本機IPv4`。用 `openssl rand -hex 32` 產生僅供營運服務使用的 `TURN_SHARED_SECRET`，並將 `.env` 權限設為 600。Caddy 會為網域申請公信 TLS 憑證。

```sh
docker compose config --quiet
docker compose up -d --build
docker compose ps
```

對 `https://服務網域/health` 送出 HTTP 請求，應取得 200。App 的 WSS 路徑為 `wss://服務網域/signal`。WebRTC 直接連線失敗時可使用 coturn。Android 只從 WSS 收到短效 TURN 憑證，且會隨訊號連線更新，營運密鑰不會放進 App。手動部署時也可使用其他相容 coturn REST 的 TURN 服務，將 `TURN_URLS`、`TURN_SHARED_SECRET` 和選填 `STUN_URLS` 提供給 Node 程序。

## 發行 App

從 Repository 根目錄執行下列命令，將範例換成營運網域。正式發行另使用專案自己的簽署憑證。

```sh
./gradlew :app:bundleRelease -PrideSignalUrl=wss://voice.example.org/signal
```

CI 也可將相同值設為 `RIDE_SIGNAL_URL` 環境變數。Release 必須有 WSS 端點。Debug 可以省略端點以測試純藍牙房間。

## 上線前驗證

- 從外部網路查驗 TLS 與 WSS 房間加入。用兩支連至不同網路的 Android 手機確認 ICE 與 TURN 雙向語音。
- 確認附近藍牙裝置仍可離線交談，並測量移動後跨網路接回、鎖屏與多人通話。實機驗證仍待執行。
- 依服務人數調整 coturn 容量配額與防火牆，監測中繼使用和流量。Compose 提供單機起點。

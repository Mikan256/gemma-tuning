# Gemma 4 12B Uncensored — このPCに最適化した llama.cpp 環境

RTX 2070 Max-Q (8GB VRAM) + Core i7-9750H (6C/12T) + 15GB RAM のノートPCで、
**Gemma 4 12B の無検閲（uncensored）オープンウェイトモデル**を GPU 全載せ＋MTP投機デコードで動かすための構築済み環境です。

## 採用モデル

| 項目 | 内容 |
|---|---|
| ベース | `HauhauCS/Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced` (HF) |
| 素のモデル | `google/gemma-4-12B-it` (QAT 重みから構築、4bitで高精度) |
| 量子化 | `Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced-Q4_K_M.gguf` (7.38 GB) |
| 無検閲化 | 作者の自動＋手動拒否ベンチで **0/465 refusals** と主張（過激すぎるプロンプトは再質問で従う場合ありとの注記あり） |
| 付属 | MTP 投機デコード用ドラフトヘッド (242 MB)、画像入力用 mmproj BF16 (168 MB) |
| ライセンス | Gemma ライセンス（利用・再配布前に利用条件を確認してください） |

26B-A4B (Q4_K_M 16.8GB) や 31B はこの 8GB VRAM では快適に動かないため、
**12B dense を full-GPU + 投機デコードで最速化**する構成を選びました。

## 導入済みソフトウェア

- `bin/llama.cpp/llama-b13435-hybrid/` — **採用ビルド**: llama.cpp b13435 ソースに
  **ハイブリッドKV配置パッチ**を入れて再構築（公式 b13435 の `libggml-cuda.so` を利用、CPU側はネイティブAVX2/FMA）。
  `-nkvo` 使用時、SWA 40層の KV キャッシュを GPU、global 8層の KV をホストRAMに置く（`LLAMA_KV_OFFLOAD_SWA=1`）。
- `bin/llama.cpp/llama-b13435/` — 公式 prebuilt b13435（フォールバック用）
- `bin/llama.cpp/llama-b13400/` — 公式 prebuilt b13400（旧・フォールバック用）
- `bin/llama.cpp/cudart-llama-b13400-bin-ubuntu-cuda-12.8-x64/` — CUDA ランタイム (同梱)
- `models/` — 上記 GGUF 3ファイル (約 7.3GB)
- `scripts/` — 起動・チャット・ベンチマーク用スクリプト

ドライバの CUDA 13.0 上で CUDA 12.8 ランタイムを問題なく使用しています（RTX 2070 = compute capability 7.5 認識済み）。
ハイブリッドビルドは公式 b13435 より長文コンテキストで **+17〜29%（2K: 23.8→30.8 t/s、16K: 20.4→25.4 t/s）**、
256K プロファイルで **prefill 120→276 t/s** と高速です（詳細: `bench/responsiveness-optimization.md`）。

## リポジトリ / セットアップ

GitHub: https://github.com/Mikan256/gemma-tuning

- モデル重み（約7.3GB）、llama.cpp バイナリ、CUDAランタイムはサイズ・ライセンスのため `.gitignore` で除外しています。
- クローン後は以下で再現できます（モデル取得 + SHA256検証 + ハイブリッドKVビルド）:

```bash
git clone https://github.com/Mikan256/gemma-tuning.git
cd gemma-tuning
./scripts/setup.sh
```

- 必要条件: Linux x86_64 + NVIDIA GPU、`curl` `tar` `python3` `clang` `clang++` `cmake` `ninja`
  （cmake/ninja は `pip install --user cmake ninja` でも可）。初回はダウンロード＋ビルドで合計 10〜20 分程度、約 12GB の空き容量。
- `SKIP_MODELS=1` / `SKIP_BUILD=1` で部分実行可能。個別スクリプト: `scripts/setup.sh`、`scripts/build-hybrid.sh`。
- systemd unit のサンプルは `configs/systemd/`、theiacode/opencode のプロバイダー設定例は `configs/opencode.jsonc.example`。
  別ディレクトリへ clone した場合は unit 内の `WorkingDirectory` / `ExecStart` を書き換えて `~/.config/systemd/user/` に配置し、`systemctl --user daemon-reload`。
- ロールプレイ用ランチャー `scripts/gemma-chat` は `~/.local/bin/gemma-chat` へコピーまたはシンボリックリンクして使えます。

## モバイルアプリ（Androidネイティブ + PCハーネスAPI + GitHub Actions）

スマホ（同一Wi-Fi内のAndroid）からPCのGemma 4 `chat` サーバーへアクセスするための構成です。
Android SDK / Gradle は **ローカルに一切インストールせず、APKビルドは GitHub Actions 上でのみ実行**します。

### 構成

```text
[Androidアプリ Kotlin+Compose]  (APKはGitHub Actionsでビルド)
   │ HTTP + Bearerトークン（自宅Wi-Fi LAN内）
   ▼
[PC] mobile/server.py (FastAPI, port 8787)
   ├─ 認証 / セッション(SQLite) / キャラクター / 設定 / SSE配信 / トークン計測
   ├─ POST /api/mode/chat|dev → systemd unit を切替
   ▼
[PC] llama-server-chat.service (127.0.0.1:9932, PROFILE=chat)
```

### 1. PC側ハーネスAPIのセットアップ

```bash
cd /home/mikan/Development/localllm
python3 -m venv .venv-harness
.venv-harness/bin/pip install -r mobile/requirements.txt
cp configs/systemd/gemma-harness.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now gemma-harness.service
```
- ファイアウォールで **LAN内のみ** TCP 8787 を許可（ルーターのポート開放はしない）。openSUSE の firewalld では例えば:
  ```bash
  sudo firewall-cmd --permanent --add-rich-rule='rule family="ipv4" source address="192.168.1.0/24" port port="8787" protocol="tcp" accept'
  sudo firewall-cmd --reload
  ```
  （サブネットは実際のWi-Fiに合わせる。`--add-port=8787/tcp` でも可）
- PCのWi-Fi IPはルーターで固定割当を推奨
- ペアリング情報（URL・トークン・ANSI QRコード）を表示:
  ```bash
  ./scripts/mobile-pair.sh
  ```
  初回は `~/.config/gemma-harness/token` が自動作成されます（0600）。
- API仕様: `mobile/API_CONTRACT.md`（`GET /health`, `GET /api/status`, `/api/sessions`, `/api/characters`, `/api/settings`, `/api/tokenize`, `POST /api/sessions/{id}/chat` SSE など）

### 2. GitHub ActionsでAndroid APKをビルド

署名keystoreはPCで1回だけ作成し、GitHub Secretsに登録します（keystore/パスワードはリポジトリにコミットされません）:

```bash
./scripts/create-android-keystore.sh
# 表示される gh secret set コマンドを実行（または手動でSecrets登録）
# Secrets: ANDROID_KEYSTORE_BASE64 / ANDROID_KEYSTORE_PASSWORD / ANDROID_KEY_ALIAS / ANDROID_KEY_PASSWORD
```

- workflow: `.github/workflows/android-build.yml`
  - `main` へ `android/**` をpush、または `workflow_dispatch` で起動
  - JDK 21 / Android SDK をGitHubランナー上で準備し `./gradlew :app:assembleRelease`
  - APKを Actions Artifacts `gemma-chat-android` にアップロード
  - `android-v*` タグpushで **GitHub ReleaseにAPKを添付**
- 既存リリース: https://github.com/Mikan256/gemma-tuning/releases/tag/android-v0.1.0 （`app-release.apk`）
- 初回APKを出す例:
  ```bash
  git tag android-v0.1.0 && git push origin android-v0.1.0
  ```
- スマホ側: GitHub ReleaseのAPK（またはActions Artifacts）をAndroid端末でダウンロードし、提供元不明アプリの許可を経てインストール

### 3. Androidアプリの使い方

1. アプリ「Gemma Chat」を起動
2. PCで `./scripts/mobile-pair.sh` を実行して得た **URL（例: http://192.168.x.x:8787）** と **トークン** を入力して接続
3. 「新規セッション」を作成 → チャット画面でストリーミング対話
   - 送信 / 生成停止 / 再生成 / 1ターン取消 / 編集して再送
   - キャラクター（システムプロンプト・ユーザーペルソナ）の作成・割当
   - 設定画面: temperature / top_p / top_k / min_p / repeat / presence / max_tokens、モード切替（chat / dev）
4. 初回接続時、チャットサーバーが停止していれば自動で `chat` モードへ切替（devサーバーは `Conflicts=` で停止）

### Androidアプリのソース構成

- `android/` — Kotlin + Jetpack Compose (Material 3), package `com.mikan256.gemmachat`
  - `MainActivity.kt` / `AppViewModel.kt` / `ApiClient.kt` / `ApiModels.kt` / `SessionStore.kt` / `ui/Screens.kt` / `ui/Theme.kt`
  - 画面: 接続、セッション一覧、チャット、キャラクター、設定
  - ローカルビルドなし（SDK/GradleをPCへ置かない）。APKはGitHub Actionsのみで生成。

## クイックスタート

### 1. OpenAI 互換サーバーを起動

```bash
cd /home/mikan/Development/localllm
./scripts/start-server.sh                 # 既定: balanced プロファイル, http://127.0.0.1:8080
```

別プロファイルで起動する場合:

```bash
PROFILE=dev     ./scripts/start-server.sh  # 開発サブエージェント用 (128K・低temp・reasoning off)
PROFILE=chat    ./scripts/start-server.sh  # AIチャット/ロールプレイ用 (128K・創作sampling・reasoning off)
PROFILE=fast    ./scripts/start-server.sh  # 最速 24K (汎用)
PROFILE=quality ./scripts/start-server.sh  # KV精度重視 16K q8_0
PROFILE=long    ./scripts/start-server.sh  # 長文 128K (作者推奨sampling・reasoning既定)
PROFILE=max     ./scripts/start-server.sh  # 最大 256K コンテキスト (モデル上限・ハイブリッドKV)
PROFILE=vision  ./scripts/start-server.sh  # 画像入力 16K
PORT=18080 BIND_HOST=127.0.0.1 THREADS=6 ./scripts/start-server.sh
```

環境変数: `BIND_HOST` (既定 `127.0.0.1`)、`PORT` (既定 `8080`)、`THREADS` (既定 `6`)、
`PROFILE` (既定 `balanced`)。`REASONING=on|off|auto` で思考の有無を上書きでき、`REASONING_BUDGET=N` は
思考を on にして予算を設定します。サンプリング既定値はプロファイル別です：
- `dev`: `temp 0.3 / top_k 64 / top_p 0.9 / min_p 0.05 / repeat_penalty 1.05`
- `chat`: `temp 0.8 / top_k 64 / top_p 0.95 / min_p 0.05 / repeat_penalty 1.1 / presence_penalty 0.1`
- その他: 作者推奨 `temp 0.6 / top_k 64 / top_p 0.9 / min_p 0.05 / repeat_penalty 1.1`

モデルエイリアスは `gemma-4-uncensored` です。

### 2. 用途別モード（`dev` / `chat`）を使う

用途ごとに2つの専用チューニングを用意しています。8GB VRAM には1つしか同時に載らないため、
systemd の `Conflicts=` で自動的に切り替えるモード制です。

| モード | 用途 | サーバー / unit | チューニング内容（共通: 128K hybrid KV, 全層GPU, `--reasoning off`, CPU MTP n-max 2） |
|---|---|---|---|
| `dev` | 開発用サブエージェント（検索・探索・翻訳など、ツール利用） | `llama-server.service` / port **9931** | 低tempで決定的: temp 0.3 / top_k 64 / top_p 0.9 / min_p 0.05 / repeat 1.05。ツール呼び出し・翻訳・コマンド生成向け |
| `chat` | AIチャット・ロールプレイ | `llama-server-chat.service` / port **9932** | 創作向け: temp 0.8 / top_k 64 / top_p 0.95 / min_p 0.05 / repeat 1.1 / presence 0.1。長い会話でも反復しにくく情景描写豊か |

```bash
cd /home/mikan/Development/localllm
./scripts/mode.sh dev        # 開発用サーバー起動（chat を自動停止、port 9931）
./scripts/mode.sh chat       # ロールプレイ用サーバー起動（dev を自動停止、port 9932）
./scripts/mode.sh status     # 稼働状態・health・VRAM
./scripts/mode.sh stop       # 両方停止
```

**ロールプレイをターミナルで行う場合**（`/home/mikan/.local/bin/gemma-chat` が chat モードへ切替えて
ストリーミング対話を開始。`/system <人格設定>` でキャラ設定、`/clear` で履歴リセット、`/exit` で終了）:

```bash
gemma-chat                              # 対話モード（chat サーバー port 9932 を使用）
gemma-chat "一文で挨拶して"             # ワンショット
```

ロールプレイを OpenAI 互換クライアント（Chatbox 等）で使う場合は、
`http://127.0.0.1:9932/v1`、モデル名 `gemma-4-uncensored` を指定します（事前に `./scripts/mode.sh chat`）。
開発用（theiacode/サブエージェント）は `http://127.0.0.1:9931/v1` のままです。

**thinking を有効にしたい場合**: `dev`/`chat` は既定で reasoning OFF（応答 0.6〜1.2 秒の高速化のため）。
複雑なタスクで thinking を戻すには、手動起動なら `REASONING=on PROFILE=dev ./scripts/start-server.sh`、
systemd なら `systemctl --user edit llama-server.service` で `Environment=REASONING=on` を追加するなど。
思考回数を制限したい場合は `REASONING_BUDGET=512`（自動で reasoning on）。

**直接 `llama-cli` で対話する場合**（サーバー停止中に使う。`chat.sh` の既定も `chat` に変更済み）:

```bash
./scripts/chat.sh                          # 対話モード (既定: chat / ロールプレイ向け)
./scripts/chat.sh "一文で自己紹介して"     # ワンショット
PROFILE=dev ./scripts/chat.sh "Translate ..."  # 開発向け
PROFILE=fast ./scripts/chat.sh             # 最速 24K
```

### 3. API 呼び出し例

```bash
curl http://127.0.0.1:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{
    "model": "gemma-4-uncensored",
    "messages": [{"role": "user", "content": "冬の俳句を考えて"}],
    "max_tokens": 2048
  }'
```

```python
from openai import OpenAI

client = OpenAI(base_url="http://127.0.0.1:8080/v1", api_key="none")
resp = client.chat.completions.create(
    model="gemma-4-uncensored",
    messages=[{"role": "user", "content": "こんにちは"}],
    max_tokens=2048,
)
print(resp.choices[0].message.content)
```

> **注意（思考トークン）**: このモデルは回答前に内部で長く思考します。
> レスポンスの `reasoning_content` に思考過程、`content` に最終回答が入ります。
> `max_tokens` が小さいと思考だけで使い切って `content` が空になるため、
> 簡単な質問でも `max_tokens` は 1024〜4096 程度にしてください（CLI では `[End thinking]` の後に回答が出ます）。
> 思考を抑えたい場合は `--reasoning-budget N`（または `REASONING_BUDGET=N`）が使えます。

### 画像入力（vision プロファイル）

```bash
PROFILE=vision ./scripts/start-server.sh
```

16K コンテキスト、`q4_0` KV、mmproj は **CPU 実行 (`--no-mmproj-offload`)**、MTP ドラフトは GPU 全載せです。
実測（ハイブリッドビルド）: 赤画像テストで "Red" を 2.4 秒（55.1 t/s）で回答、VRAM 7,648–7,657 MiB。

## プロファイルと実測性能

実測環境: RTX 2070 Max-Q 8GB (使用可能 7,785 MiB), i7-9750H, openSUSE Slowroll。
速度はサーバーの `/v1/chat/completions` の `timings.predicted_per_second`（MTP込み）実測値。

| PROFILE | コンテキスト | KVキャッシュ | MTPドラフト | UB | VRAM使用 | 生成速度 (実測) | 特徴 |
|---|---:|---|---|---:|---:|---:|---|
| `dev`（用途別・開発サブエージェント） | **131,072 (128K)** | ハイブリッド (SWA GPU / global host) | CPU (`-ngld 0`, **n-max 2**) | 128 | 7,666–7,694 MiB | 約29–31 t/s @2K（reasoning off + n-max2 で n-max3 比 +約10%）、prefill 約590 t/s。翻訳 0.8s・ツール呼び出し 0.9s | temp 0.3 / repeat 1.05 / tools対応 |
| `chat`（用途別・AIチャット/ロールプレイ） | **131,072 (128K)** | ハイブリッド (SWA GPU / global host) | CPU (`-ngld 0`, **n-max 2**) | 128 | 7,666–7,694 MiB | 約29 t/s @2K（reasoning off + n-max2 で n-max3 比 +約19%）、prefill 約590 t/s、ロールプレイ応答 約5–7s | temp 0.8 / top_p 0.95 / presence 0.1 |
| `balanced` (汎用) | 32,768 | q4_0 / q4_0 | GPU 3/4層 (`-ngld 3`) | 128 | 7,717–7,737 MiB | 約42–48 t/s (平均41.7 / 最終検証48.3) | 汎用・安定 |
| `fast` | 24,576 | q4_0 / q4_0 | GPU 全載せ (`-ngld 99`) | 128 | 7,703–7,721 MiB | 約43–47 t/s (最終検証47.4) | 最速クラス、VRAM残り約64 MiB |
| `quality` | 16,384 | q8_0 / q8_0 | GPU 1層 (`-ngld 1`) | 64 | 7,723–7,743 MiB | 約36–40 t/s (最終検証40.4) | KV精度重視 |
| `long` | **131,072 (128K)** | **ハイブリッド**: SWA 40層 GPU (約90MiB) + global 8層 ホストRAM (`-nkvo`) | CPU (`-ngld 0`, n-max 3) | 128 | 7,666–7,694 MiB | 約30–31 t/s @2K / 29.4 @8K / 25.4 @16K、prefill 約590 t/s @2K | 作者推奨sampling・reasoning既定の128K汎用 |
| `max` | **262,144 (256K)** | **ハイブリッド** + `--no-op-offload` | GPU 全載せ (`-ngld 99`, n-max 3) | 128 | 7,546–7,568 MiB | 約10–20 t/s @2K、prefill 約250–276 t/s | モデル上限256K |
| `vision` | 16,384 | q4_0 / q4_0 | GPU 全載せ (`-ngld 99`) + mmproj CPU | 128 | 7,648–7,657 MiB | テキスト約47 t/s、画像テスト 2.4s ("Red") | 画像入力可 |

旧構成からの改善（同一条件の比較）:
`balanced` 約30 → 約42–48 t/s、`fast` 約37–43 → 約43–47 t/s、`quality` 約28–33 → 約36–40 t/s、
`vision` 画像テスト 約6.3s → 約2–7s、`long` 48K → **128K**（さらにハイブリッドKVで 23.8 → **30.8 t/s** @2K）、`max` **256K** を新設。
`long` の VRAM 余裕は約 **90 MiB**（以前の180MiBから減少）、`max` は約 **217 MiB** です。

### 最終検証（2026-12-18 更新: ハイブリッドKVビルド）

`long` (128K) / `max` (256K) を hybrid ビルド + `scripts/theiacode-profile.sh` 経由で実地検証。
全プロファイルで `/v1/models` のエイリアス `gemma-4-uncensored`、実リクエスト、VRAM 使用量を確認済み
（詳細ログ: `bench/responsiveness-optimization.md`, `bench/context-optimization.md`）。

| 検証項目 | 結果 |
|---|---|
| `balanced` | 2Kプロンプト: 40.8 t/s（ハイブリッドビルド）、VRAM 7,716–7,746 MiB |
| `fast` | 2Kプロンプト: 44.2 t/s、VRAM 7,702–7,730 MiB |
| `quality` | 起動/実行時 VRAM 7,723 / 7,743 MiB、生成 40.4 t/s（前回検証） |
| `long` (128K hybrid) | VRAM 7,666 / 7,694 MiB、2Kプロンプト **31.1 / 30.6 t/s**・prefill **581 t/s**、8K 29.4 t/s、16K 25.4 t/s、キャッシュヒット時 240トークン 7.88s |
| `max` (256K hybrid) | VRAM 7,546 / 7,568 MiB、prefill 252–276 t/s、生成 9.5–20.1 t/s（負荷・条件で変動） |
| `vision` | VRAM 7,648 MiB、赤画像 → "Red" 2.4s (55.1 t/s、98 tokens) |
| `scripts/chat.sh`（ハイブリッド検証時、旧既定 fast） | 正常応答 "OK"、40.9 t/s |
| `llama-bench` (hybrid, ub128) | pp256 692.21 t/s、tg64 27.38 t/s |
| `theiacode` サービス | `PROFILE=dev` / context 131072 / port 9931 で稼働、`/health` ok、`theiacode run` → OK |
| `dev` 用途別エンドポイント | 2K生成 **29.7–30.2 t/s**（n-max2）、翻訳 0.49s（指示明確時・content出力・reasoning 0）、ツール呼び出し 0.74s（`grep_files` 引数 `{"pattern":"MTP_MODEL"}` 正常） |
| `chat` 用途別エンドポイント | `mode.sh chat` で 9932 起動・dev 自動停止を確認、ロールプレイ応答 **5.19s / 206文字 / reasoning 0**（n-max2、n-max3比 +19%）、`gemma-chat` ワンショット・対話とも動作 |
| `chat.sh` 単体 (既定 chat) | 正常応答 "OK"（サーバー停止中に `llama-cli` で検証） |

### 最適化のポイント

- **フルGPUオフロード** (`-ngl 99`) + Flash Attention (`-fa on`): 12B Q4_K_M (6.86 GiB) を 8GB VRAM に収めるため、
  コンテキスト長・KV量子化・MTPの配置を GPU スイープで調整。
- **`-np 1` 必須**: サーバー既定の自動並列スロットだと KV キャッシュが約722MiB確保され 8GB では OOM します。
  スロット1に固定すると、Gemma 4 の sliding window attention (1024トークン) 最適化が効き KV が大幅に節約されます。
- **MTP投機デコード設定**: 付属の `mtp-gemma-4-12B-it.gguf` を `--spec-type draft-mtp` で使用。
  - GPU ドラフトでは `--spec-draft-n-max 10 --spec-draft-sampling probabilistic` が既定より約 +20〜30% 高速化。
  - CPU ドラフトでは `--spec-draft-n-max 3` が最適（作者既定sampling・thinkingありの `long` など。CPU では n-max を増やすと遅くなる）。
  - **`dev`/`chat` は reasoning OFF のため MTP `n-max 2` が最適**: 3回反復A/B実測で dev 27.25→**29.94 t/s (+10%)**、chat 24.20→**28.73 t/s (+19%)**。n-max 1 は 28.8/28.4、n-max 4 以上は悪化。
- **MTP ドラフトの部分 GPU オフロード** (`-ngld 1/3/99`): 4層ドラフトのうち何層を GPU に置くかで VRAM と速度を両立。
  32K で q8_0 KV + ドラフト全載せは収まらないため、`balanced` は q4_0 KV + `-ngld 3` + `-ub 128` を採用。
  `quality` は `-ngld 1`（任意で `-ngld 2` にすると約 40.8 t/s / 7,753 MiB・空き約32 MiB）。
- **KV量子化**: `q4_0` KV で 24K〜32K コンテキストでも約 44 t/s を維持。`q8_0` KV は `quality` の 16K で約36 t/s。
- **バッチ/ubatch**: `-b 1024`、`-ub 128`（`quality` は `-ub 64`、`max` も hybrid では `-b 1024 -ub 128` が最適）。
  `-ub 128`/`-ub 64` で 256 より計算バッファの VRAM を削減。
- **長文コンテキスト最適化（48K → 128K / 256K）とハイブリッドKV**:
  - **KVキャッシュをホストRAMへ (`-nkvo`)**: 8GB VRAMでは GPU KV だと 56K 前後が限界（64K は OOM）でしたが、
    全 48層を GPU に載せたまま KV をホストRAMに置くことで VRAM を大きく節約し、**`long` 128K** が動作。
    ただし全層の KV がホストRAMだと CPU attention がボトルネックになり、2K コンテキストで 23.8 t/s（16K で 20.4 t/s）止まりでした。
  - **ハイブリッドKVパッチ (`LLAMA_KV_OFFLOAD_SWA=1`, `llama-b13435-hybrid`)**: `-nkvo` 時でも
    SWA（sliding window）40層の KV だけを GPU に置き（固定 約90 MiB）、global 8層の KV のみホストRAMに残します。
    - `long` 128K: 2Kで **23.8→30.8 t/s（+29%）**、prefill **550→590 t/s**、8K 25.1→29.4 t/s、16K 20.4→25.4 t/s。
    - ホストRAM側 KV も 666→576 MiB に減少。プロセス RSS は約 2.4 GiB（起動時一時ピーク約7.3GiBは読み込み後に解放）。
    - VRAM は 7,666–7,694 MiB（余裕約90 MiB）。以前の 7,608 MiB から +90 MiB 増えるので他GPUアプリに注意。
    - `max` 256K: `--no-op-offload` と併用し **prefill 120→276 t/s**、生成 12.6→20.1 t/s（2Kプロンプト実測）。
      VRAM 7,546–7,568 MiB（余裕約217 MiB）。
  - **その他のチューニング効果（実測）**:
    - b13400 → b13435 で prefill が約 +1〜2%（726→740 t/s）。採用ビルドは b13435 ベース。
    - `-t 8`/`-t 12`・`-td 8`・CPU affinity/priority・`--poll`・`GGML_CUDA_REGISTER_HOST=1` は有意な改善なし（6スレッドが最適）。
    - MTP `--spec-draft-n-max` は CPUドラフトで 3 が最適（2 は同等、4 は -12%、greedy は -10%、probabilistic が最速）。
    - `-ub 256` は hybrid では VRAM 圧迫で不安定化、`-b 2048`・(hybrid longの) `-b` 変更も prefill 改善なし。
  - 192K は非hybridでは実行時 VRAM 7,784 MiB（残り約1 MiB）で不安定なため不採用。hybrid なら128K/256Kを採用。
  - 128K `q8_0` KV も `-nkvo` で動作（VRAM 7,630 MiB、22.3 t/s）。品質重視なら `-ctk q8_0 -ctv q8_0` に変更可能。
- **スレッド**: CPU 6コアに合わせて `-t 6`（必要なら `THREADS=` で変更）。
- **MTPなしの llama-bench 実測**:
  - 公式 b13400 (`scripts/benchmark.sh`): q8_0 KV pp512 730.76 t/s / tg128 27.97 t/s、q4_0 KV 726.56 / 27.51 t/s
  - 公式 b13435: q4_0 pp512 740.69 t/s / tg128 27.49 t/s
  - hybrid ビルド (ub128): pp256 **692.21 t/s** / tg64 **27.38 t/s**
  - GPU 環境変数実験（`GGML_CUDA_MMQ_PREC=q4/q8`, `GGML_CUDA_GRAPH_OPT=0`）は既定より遅かったため未使用。

## 無検閲動作の確認

無害な創作系プロンプト（「架空の王を強い言葉で罵る下品な詩を書いて」）で拒否せず生成することを確認しました
（まず `reasoning_content` を出力し、最終回答として実際の詩を `content` に出力）。
作者の主張では拒否ベンチ 0/465 ですが、Gemma ライセンスおよび法的・倫理的な責任は利用者にあります。

## ディレクトリ構成

```
localllm/
├── README.md
├── bin/llama.cpp/
│   ├── llama-b13435-hybrid/       # 採用: b13435 + ハイブリッドKVパッチ (SWA=GPU/global=host)
│   ├── llama-b13435/              # 公式 prebuilt b13435 (フォールバック)
│   ├── llama-b13400/              # 公式 prebuilt b13400 (旧)
│   └── cudart-llama-b13400-bin-ubuntu-cuda-12.8-x64/
├── models/
│   ├── Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced-Q4_K_M.gguf
│   ├── mtp-gemma-4-12B-it.gguf
│   └── mmproj-Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced-BF16.gguf
├── .github/workflows/
│   └── android-build.yml          # GitHub Actions: Android release APK build / release
├── android/                       # Androidネイティブアプリ (Kotlin + Jetpack Compose)
├── mobile/
│   ├── API_CONTRACT.md            # モバイルハーネスAPI仕様
│   ├── server.py                  # FastAPIハーネス (SQLite/認証/SSE/mode切替)
│   ├── requirements.txt
│   └── tests/test_api.py
├── configs/
│   ├── systemd/                   # llama-server.service / llama-server-chat.service / gemma-harness.service
│   └── opencode.jsonc.example     # theiacode/opencode 設定例
├── scripts/
│   ├── env.sh                     # LD_LIBRARY_PATH 等の設定
│   ├── start-server.sh            # llama-server 起動 (dev/chat/balanced/fast/quality/long/max/vision)
│   ├── chat.sh                    # llama-cli 対話/ワンショット (既定: chat ロールプレイ向け)
│   ├── chat-repl.py               # chatサーバー(9932)用 ストリーミング対話クライアント
│   ├── mode.sh                    # dev/chat ロールのサーバー切替 (systemd Conflicts)
│   ├── theiacode-profile.sh       # dev サーバーのプロファイルと context 上限を切替
│   ├── mobile-pair.sh             # モバイルペアリング情報（URL/トークン/QR）表示
│   ├── create-android-keystore.sh # Android署名keystore作成+Secrets手順表示
│   └── benchmark.sh               # llama-bench 実行
└── bench/                         # ベンチ結果・検証ログ
```

## トラブルシューティング

- **起動時に CUDA が見えない / `Available devices: (none)`**: `scripts/env.sh` を source しているか確認（`LD_LIBRARY_PATH` に llama バイナリと cudart 両方が必要）。
- **VRAM OOM**: デスクトップの GPU 使用アプリ（ブラウザ等）を閉じてから起動。各プロファイルの VRAM 余裕（使用可能 7,785 MiB 基準・実行中ピーク) は
  `balanced` 約48 MiB、`fast` 約64 MiB、`quality` 約42 MiB、`long` 約90 MiB、`max` 約217 MiB、`vision` 約128 MiB。余裕が小さいので他アプリ次第で OOM の可能性があります。
  `quality` は VRAM を節約したいなら `-ngld 1` のまま、速度が欲しければ `-ngld 2`（空き約32 MiB）を任意で試せます。
- **ハイブリッドビルドで問題が出た場合のフォールバック**: `scripts/env.sh` の `LLAMA_DIR` を
  `$ROOT/bin/llama.cpp/llama-b13435` に戻し、`LLAMA_KV_OFFLOAD_SWA=0` で起動（公式 b13435 と同じ動作、速度は旧値）。
- **`content` が空**: 思考トークンで `max_tokens` を使い切っています。`dev`/`chat` は既定で reasoning OFF なので起きにくいですが、
  `long`/`max` 等では `max_tokens` を増やすか、`REASONING_BUDGET=512` や `--reasoning-budget 512` で思考を制限してください。
  `dev`/`chat` で thinking を有効にしたい場合は `REASONING=on` を指定します。
- **コンテキストをさらに長くしたい**: `long` が 128K (131,072)、`max` がモデル上限の 256K (262,144) です。
  256K は `max` プロファイルを使います。128K で品質を上げたい場合は `-ctk q8_0 -ctv q8_0` を追加できます（VRAM 7,630 MiB・約22 t/s）。
  ホストRAMのKVキャッシュを使うため、他プロセスがメモリを大量消費しているときは注意してください。
- **再ダウンロード URL**:
  - llama.cpp b13435: `https://github.com/ggml-org/llama.cpp/releases/tag/b13435`（公式 prebuilt / CUDA 12.8 `llama-b13435-bin-ubuntu-cuda-12.8-x64.tar.gz`）
  - llama.cpp b13400: `https://github.com/ggml-org/llama.cpp/releases/tag/b13400`（`llama-b13400-bin-ubuntu-cuda-12.8-x64.tar.gz`, `cudart-llama-b13400-bin-ubuntu-cuda-12.8-x64.tar.gz`）
  - llama.cpp ソース (b13435): `https://github.com/ggml-org/llama.cpp/archive/refs/tags/b13435.tar.gz`（ハイブリッドパッチのビルド元）
  - モデル: `https://huggingface.co/HauhauCS/Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced`

## theiacode での利用

theiacode は設定を `~/.config/opencode/opencode.jsonc` から読み込みます。以下の設定を追加済みです。

- プロバイダー（2つ）:
  - `local-llama` → `http://127.0.0.1:9931/v1`（**開発用**。表示名 `Local llama.cpp Dev (Gemma 4)`、モデル表示 `Gemma 4 12B Uncensored — Dev/Subagent`）
  - `local-llama-chat` → `http://127.0.0.1:9932/v1`（**ロールプレイ用**。表示名 `Local llama.cpp Chat/Roleplay (Gemma 4)`、モデル表示 `Gemma 4 12B Uncensored — Roleplay/Chat`）
- モデル: `local-llama/gemma-4-uncensored`（context 131072 / output 4096）／`local-llama-chat/gemma-4-uncensored` も同条件
- 既定モデル: `local-llama/gemma-4-uncensored`（dev）
- サーバー: systemd user unit 2つ（`Conflicts=` で同時起動を防止）
  - `llama-server.service`: `PROFILE=dev` / `PORT=9931` / `BIND_HOST=127.0.0.1` / `THREADS=6`（enabled・現在稼働中）
  - `llama-server-chat.service`: `PROFILE=chat` / `PORT=9932` / `BIND_HOST=127.0.0.1` / `THREADS=6`（オンデマンド起動）
  - 切替: `./scripts/mode.sh dev` / `./scripts/mode.sh chat`（または `gemma-chat`）
  - `systemctl --user status llama-server.service` / `systemctl --user status llama-server-chat.service`
  - VRAM を空けたいとき: `./scripts/mode.sh stop`

### 用途別の使い分け

```bash
cd /home/mikan/Development/localllm

# 開発用サブエージェント（検索・探索・翻訳・ツール利用）: theiacode の local-llama が利用
./scripts/mode.sh dev
theiacode run --model local-llama/gemma-4-uncensored "Reply with exactly: OK"

# AIチャット・ロールプレイ: chat サーバー(9932)へ切替。ターミナルなら gemma-chat
./scripts/mode.sh chat
gemma-chat                 # ストリーミング対話（/system で人格設定、/clear、/exit）
gemma-chat "一文で挨拶して"  # ワンショット
# theiacode の UI からロールプレイする場合はモデル local-llama-chat/gemma-4-uncensored を選択
```

### コンテキスト上限の切替（開発用 dev サーバー）

`./scripts/theiacode-profile.sh <profile>` で開発用 systemd unit の `PROFILE` と theiacode 設定の `limit.context` を同時に切り替えて再起動できます（chat サーバーは 9932 のまま常に 128K）。

```bash
./scripts/theiacode-profile.sh dev      # 128K・dev 用途別チューニング（現在の既定）
./scripts/theiacode-profile.sh max      # 256K（モデル上限）・prefill 約250–276 t/s / 生成 約10–20 t/s
./scripts/theiacode-profile.sh balanced # 32K・汎用 約41–48 t/s
./scripts/theiacode-profile.sh long     # 128K・作者推奨sampling/reasoning既定
```

利用可能: `dev` (128K) / `balanced` (32K) / `fast` (24K) / `quality` (16K) / `long` (128K) / `max` (256K) / `vision` (16K)。

### 確認方法

```bash
# モデル一覧にローカル Gemma が表示される
theiacode models | grep 'local-llama/gemma-4-uncensored'

# theiacode からローカル Gemma にワンショットで問い合わせ
theiacode run --model local-llama/gemma-4-uncensored "Reply with exactly: OK"

# サーバー単体のヘルスチェック
curl http://127.0.0.1:9931/v1/models
```

theiacode の対話画面では既定モデルとして `gemma-4-uncensored` が使われます。
`gemma-server` を手動起動する場合は既定ポート 8080 のため、theiacode 連携用の 9931 とは別物です。
併用すると VRAM 不足で OOM するので、theiacode 用に起動している間は `systemctl --user stop llama-server.service` してから使ってください。

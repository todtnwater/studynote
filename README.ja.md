[한국어](README.md) | **日本語**

# StudyNote

1日9時間の授業を録音すると、自宅のGPUノートPCが文字起こしと要約を行い、ノートに添付する学習ノートサイトです。
Notionで授業を整理する中で長時間の録音が扱いにくかったため自作し、現在は仲間と一緒に使っています。

- **音声を外部のAIサービスに送りません。** 文字起こし・要約・翻訳はすべて自宅の機器で処理します。
- **文字起こしが終わった音声ファイルは削除します。** 残るのはテキストだけです。

## 主な機能

| 機能 | 内容 |
|---|---|
| 長時間録音 | ブラウザで最大9時間の連続録音。マイク、または画面共有の音声＋マイク（Zoom授業） |
| リアルタイム字幕 | 録音中に韓国語・日本語・英語を自動判別して字幕を表示、字幕の翻訳 |
| 文字起こし・要約 | 録音終了後、テーマ別に整理したノートを作成してページに添付 |
| ノート | 階層ページ、WYSIWYG編集、画像・ファイル添付、Notionエクスポート（zip）の取り込み |
| 検索 | ページ・文字起こし・要約をまとめて検索（韓国語・日本語対応） |
| 共有 | ログイン不要の公開リンク、チームメンバーの招待（閲覧／編集） |
| 管理 | 新規登録の承認、ユーザーごとの録音許可、ジョブ状況の確認画面 |

## 構成

```mermaid
flowchart LR
    B[ブラウザ] -->|5分単位でアップロード| S[Spring Boot サーバー]
    S --- D[(MySQL 8)]
    W[Python ワーカー<br/>文字起こし CPU・要約 GPU] -->|ジョブを要求| S
    S -->|音声データ| W
    W -->|文字起こし・要約の結果| S
    B -.->|録音中の音声| S
    S -.->|音声を転送| L[リアルタイム字幕サーバー<br/>CPU]
    L -.->|字幕・翻訳| S
```

実線は保存される文字起こし、点線は録音中に表示するリアルタイム字幕の流れです。
ワーカーがサーバーへジョブを取りに行く方式のため、文字起こしワーカー側でポートを開ける必要がありません。

## 開発で解決したこと

**ワーカーが処理中に停止したら？**
ジョブの取得時に `FOR UPDATE SKIP LOCKED` でロックし、2台のワーカーが同じジョブを取らないようにしています。ワーカーは60秒ごとに生存を通知し、15分間通知がなければサーバーがそのジョブを再度割り当てます。

**8GBのGPU1台で文字起こしと要約を両立するには？**
当初はWhisper（文字起こし）とLLM（要約）がGPUを共有しており、メモリ不足でジョブが失敗していました。そこで文字起こしをCPUで動くTinyASRに移し、GPUは要約専用にしました。また、一時的なエラーで再試行回数を使い切らないよう、失敗するたびに1分、4分と間隔を広げて再試行します（最大3回）。

**5分の境目で発話が途切れたら？**
音声を10秒ずつ重ねて録音し、重複部分は片方だけを残します。正式な文字起こしから抜けた文は、リアルタイム字幕と照合して補います。

**LLMが存在しない内容を作り出したら？**
文字起こしが300文字未満の場合は要約しません。要約後には、原文と照合する検証ステップを設けています。

**ネットワークが切れたら？**
アップロードできなかった音声はブラウザに保存し、後から再送します。

2027年1月1日時点で2,677個の音声データを処理し、最終的な失敗は8個（約0.3%）です。原因はすべて、文字起こしをGPUで行っていた時期のメモリ不足でした。

## 使用技術

| 区分 | 技術 |
|---|---|
| サーバー | Java 17、Spring Boot 3.3、Spring Security、JPA、Thymeleaf |
| DB | MySQL 8（ngram全文検索） |
| 画面 | Vanilla JavaScript、Toast UI Editor |
| 文字起こし | [TinyASR](https://github.com/dkaraush/tinyasr)（CPU） |
| 翻訳 | [TinyTranslate](https://github.com/dkaraush/tinytranslate)（CPU） |
| 要約 | ローカルLLM（GPU）。OpenAI互換サーバーまたはOllama |
| 運用 | Ubuntu、systemd、Cloudflare Tunnel、Tailscale |

## インストール

必要なもの：JDK 17以上、Maven 3.9以上、MySQL 8.0以上。文字起こしと要約には、Pythonワーカーを動かすPCが別途必要です。

### 1. DBの作成

```sql
CREATE DATABASE study_notes DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'studynote'@'localhost' IDENTIFIED BY 'ここにパスワード';
GRANT ALL PRIVILEGES ON study_notes.* TO 'studynote'@'localhost';
```

テーブルはサーバーの初回起動時に自動で作成されます。

### 2. ビルドと実行

```bash
bash scripts/fetch-vendor.sh      # エディターのファイルを取得（初回のみ）
mvn -DskipTests package
openssl rand -hex 32              # ワーカーキーの生成

STUDYNOTE_WORKER_KEY=生成したキー DB_PASSWORD=ここにパスワード \
  java -jar target/studynote-0.1.0.jar
```

`http://localhost:8090` で新規登録すると、**最初のアカウントが管理者**になります。最初のアカウントは誰でも作成できるため、インターネットに公開する前に登録してください。2人目以降は、管理者の承認後にログインできます。

### 3. 環境変数

| 変数 | 既定値 | 説明 |
|---|---|---|
| `PORT` | 8090 | サーバーのポート |
| `DB_HOST` / `DB_PORT` / `DB_NAME` | localhost / 3306 / study_notes | DBの接続先 |
| `DB_USER` / `DB_PASSWORD` | studynote / studynote | DBのアカウント |
| `STUDYNOTE_STORAGE` | ./data | 画像と音声データの保存先 |
| `STUDYNOTE_WORKER_KEY` | （なし） | ワーカーの認証キー。空の場合、ワーカーは接続できません |
| `STUDYNOTE_SIGNUP` | true | 新規登録を許可するか |
| `STUDYNOTE_LIVE_URL` | （なし） | リアルタイム字幕サーバーのアドレス。空の場合、字幕と翻訳は無効 |

### 4. ワーカー

`worker/.env.example` を `.env` にコピーし、サーバーのアドレスとワーカーキーを設定して実行します。

```bash
cd worker
cp .env.example .env
./run_worker.sh --self-test       # 動作確認
./run_worker.sh                   # 実行
```

詳しい手順は [worker/README.md](worker/README.md)（韓国語）にあります。

既定ではTinyASRで文字起こしを行うため、`~/tinyasr` にTinyASRをビルドしておく必要があります。TinyASRの代わりにfaster-whisperをGPUで使う場合は、`.env` に `TINYASR_ENABLED=0` を設定してください。

リアルタイム字幕を使うには、TinyASRを用意したうえで `worker/live_server.py` を実行し、そのアドレスをサーバーの `STUDYNOTE_LIVE_URL` に設定します。翻訳も使う場合は、`~/tinytranslate` にTinyTranslateも必要です。

### 5. インターネットに公開する場合

- ブラウザでの録音はHTTPSでのみ動作します（`localhost` は例外）。Cloudflare TunnelなどのHTTPSアドレスからアクセスしてください。
- Cloudflareの無料プランでは、1リクエストの上限が100MBです。音声データは最大25MBのため問題ありませんが、大きなNotionのzipは自宅内からサーバーのアドレスに直接アップロードしてください。

## Zoom授業の録音

録音方式で **画面の音声＋マイク（화면 소리 + 마이크）** を選びます。PC版のChromeまたはEdgeが必要です。

- **Zoomをブラウザで開く場合（Windows、Mac、Linux）**：画面共有のウィンドウでZoomを開いている **タブ** を選び、**タブの音声の共有** をオンにします。
- **Zoomアプリを使う場合（Windows）**：**画面全体** を選び、**システム音声の共有** をオンにします。

録音する前に、講師と参加者の同意を得てください。

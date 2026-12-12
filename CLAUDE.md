# CLAUDE.md — Spectrum ハイウェイ（引き継ぎメモ）

このファイルは Claude Code が作業の最初に読むためのメモです。詳しい説明・更新履歴は `README.md` にあります。

## アプリの概要

- Android アプリ「Spectrum ハイウェイ」。スマホと Android Auto（車の画面）に対応。
- 音楽プレーヤー表示とスペクトラムアナライザーの **Spectrum** と、高速道路の前方の IC / JCT / SA / PA までの距離・到着予定時刻を出す **ハイウェイモード** を 1 つにしたもの。
- 高速道路の外では Spectrum を全画面表示。高速道路に入ると自動で 2 画面（左 Spectrum : 右ハイウェイ = 4 : 5）。
- 現在の版は **v2.25.0**（`app/build.gradle.kts` の `versionName`）。v2.0 以降の変更点は README の「今回の更新」「v2.x の更新」の表を参照。

## 利用者について

- 利用者は日本語で依頼します。返答・README・画面の文言は日本語で書いてください。
- 利用者は PC で直接ビルドしていません。GitHub リポジトリ **HighwayModeAPP** の main で GitHub Actions の **build-app** を手動実行し、できた AAB を Play Console の**内部アプリ共有**に上げ（v2.21 から。それまでは内部テスト）、リンクから入れて実機（スマホ＋車）で確認しています。
- **作業が終わったら、利用者から別の指示が無い限り、コミット → プッシュ → Pull Request を作って main へマージし、main で GitHub Actions の build-app を実行するところまで行ってください**（利用者の指示。v2.4 から）。build-app が成功したら、実行結果の URL と成果物（v2.23.1 から Artifacts の `HighwayMode-app-v<版>-<版番号>` の中の `HighwayMode-v<版>-<版番号>.aab`。版番号は実行の記録の「版番号」か Summary に出る）を知らせます。利用者はその AAB を Play Console に上げます（v2.22 からクローズド テスト。内部アプリ共有に APK を上げることもある。どれも Google Play ストアが入れるので「Google Play から入れた」扱い）。
- 地図データの作り直し（build-hwdb）は毎週自動で動くので、利用者に頼まれたときだけ手動で実行します（そのときは build-hwdb が終わってから build-app を実行する。build-app は公開済みの最新の地図データを同梱するため）。v2.25 から、build-hwdb は公開中のデータと比べて**変わったときだけ公開**する。手動実行のときは mode（auto・force・check）を選ぶ（下の「ビルドとテスト」の「地図データの公開（v2.25）」）。確かめるだけなら、作業用のブランチで mode=check（main 以外のブランチからは公開しない）。
- 利用者は手元のフォルダ（GitHub Desktop、Windows）も使います。古いフォルダの中身で置き換えると `.github`（build-app）などが消えるので（v2.4 の直前に一度消えた）、手元で触る前に「Fetch origin → Pull origin」で main を最新にするよう案内してください。
- 変更をまとめて渡すときは、README の先頭に「今回の更新（vX.Y）」の表（ご要望 → 対応）を追加し、それまでの「今回の更新」は「vX.Y の更新」に改名してください。版を上げるときは `versionName` も更新してください。

## 構成

| モジュール | 内容 |
|---|---|
| `:core` | Android に依存しない演算（純粋な Kotlin/JVM）。地図データ（HWDB）、道路グラフ、マップマッチング、前方経路（カーナビの案内に合わせる `route/NavGuide`、ナビの通知の文字の読み取りと案内かどうかの判定 `route/NavText`。v2.16、案内地点を過ぎたあとの道なりの表示 `route/NavFollow`。v2.24）、到着予測、渋滞、オービス、エンジン統合（`HighwayEngine`）、GPS の測位が途切れたかの判定（`engine/GpsReception`。v2.24）、電池の節約の判定（`PowerPolicy`）、Android Auto の切断後に常駐を止める判定（`engine/DisconnectPolicy`）、画面の切替判定と区画割り（`dual/HighwayPresence`, `dual/DualGeometry`）、スペアナの解析（`audio/WaveStitcher`・`BandAnalyzer`・`SpectrumMapper`。v2.15。高さと曲の音量は v2.16 で作り直し）、主要バイパスの判定（`graph/BypassClassifier`）、地図データの中身の比べ方と前の版からの差分ファイル（`hwdb/HwdbDiff`・`hwdb/HwdbPatch`。v2.25）、設定の書き出し・読み込みのファイルの形（`backup/SettingsArchive`。v2.19）、TomTom の道路の流れ（`traffic/TomTomFlowTiles`・`TomTomFlowSegments`、ベクトルタイルの読み取り `traffic/VectorTile`、経路の近くだけ残す `traffic/RouteCorridor`。v2.23）。**JVM 上でテストできる** |
| `:app` | Android アプリ。`com.example.spectrum`（Spectrum：音声解析 `SpectrumEngine`、音声の自動探索 `SessionProber`、描画 `PlayerRenderer` / `PlayerView`、スペアナの表示の種類ごとの描画 `SpectrumPainter`、昔のカーオーディオの 3 つの表示 `CarAudioPainter`、ジャケットの色 `ArtPalette`、見た目の設定 `SpectrumStyle`、通知の受け渡し `NotificationHooks`、音楽の画面に出すカーナビの案内 `Guidance`）と `com.example.highwaymode`（スマホ画面、常駐サービス、`engine/EngineHost`、`car/DualCarScreen`（Android Auto）、`ui/PanelRenderer`（ハイウェイ側の描画）、`ui/SettingsActivity`（設定画面）・`ui/DevSettingsActivity`（開発者向け設定）・`ui/SpectrumPickers`（スペアナの見本・選ぶ画面）、`nav/NavNotifications`（ナビのアプリ（Google マップなど）の通知の読み取り）、`car/CarTemplates`（車の画面の決まりと共通の部品）、`CarAutoStop`（切断後に常駐を止める）、`CrashLog`・`HighwayApp`（不具合の記録・起動時の準備。v2.21）） |
| `:datatool` | PC・CI 用の地図データ（HWDB）作成ツール |

ファイル構成の詳細は README の「ファイル構成」。

### 押さえておくべき設計

- **Android Auto**：Car App Library 1.8.0-rc01（v2.17 で 1.7.0 から更新）、`NavigationTemplate` ＋ Surface に自前で描画（`DualCarScreen`）。
  - **「アップデートを確認」（v2.17）**：利用者の報告「Android Auto で、左上に常に『アップデートを確認』と出て、メニュー・画面切替のボタンが出ない」。右上（右ハンドルの車では左上）のボタンは Android Auto が描く場所で、この文字はアプリのものではない。Car App Library 1.8.0-rc01（2026-08-26）に「セキュリティの修正。古い版なら更新を」とあり、Android Auto が古いライブラリのアプリにボタンの代わりにこれを出していると推測して更新した（**確証は無い**。この環境から Google の Maven につながらないので、ライブラリの API の変化は GitHub Actions のビルドで確かめた）。あわせて、**下部の切替バーを車の画面でもいつも出し、右端に［≡］メニュー**（`ModeBarRenderer.showMenuButton`・`menuAsLines`。押すと `CarMenuScreen`）を付けた（ボタンが出ない車でも画面のタッチで操作できるように）。開発者向け設定の「車の画面の表示範囲（確認用）」の 1 行目に、取り決めた Car App API レベル（`carContext.carAppApiLevel`）を出す。まだ出ると言われたら、その値と Android Auto の版をもらう。
  - **画面の大きさ（v2.17）**：`DualGeometry.car` は、安定した範囲（`onStableAreaChanged`）の下端が上がっていればその上にバーを出し（高さの 60% 以上のときだけ）、縦長の画面（幅が高さの 0.9 倍未満）の 2 画面はスマホの縦画面と同じく上下（上にハイウェイ、下に音楽）。音楽の画面は 800×480・1024×600・1280×720・1920×720 の大きさで描いて確かめた（作業用フォルダの `preview` の `screen_car*`）。
  - **2 画面の下部バー（v2.18）**：利用者の指示「2 画面のとき、下の［音楽］［2画面］［ハイウェイ］を画面の右半分（ハイウェイ側）に収め、音楽側を一番下まで表示して大きく」。`DualGeometry.arrange` の SPLIT（左右）は、バーをハイウェイ側の下だけ（`Box(mx + div, areaB, r, bottom)`）、音楽側と区切り線は表示範囲の下端まで。車・スマホの横画面の両方。音楽だけ・ハイウェイだけ・上下の 2 画面（縦長の画面）は、今までどおり下に横いっぱい。利用者の車（800×480。下に Android Auto の列があり、安定した範囲の下端 383）は、音楽側が 357×323 → 357×383（`vh` 362 → 429）になり、縦長の並び（上に 3 行、中央にジャケット）に変わる。バーは幅 約 440px で `ModeBarRenderer` の `wide` にならないので、左の情報（渋滞の要約・案内）は出ず、ボタンが横いっぱいに並ぶ。テストは `DualModeTest.geometry_splitBarStaysOnHighwaySide`。
  - 描画は専用スレッド（THREAD_PRIORITY_DISPLAY）で、30fps（一時停止中 15fps、ハイウェイだけのとき 10fps。下のバーの曲名を流している間は 30fps）。開発者向け設定の「車の画面を 60fps で描く（試験）」（`Prefs.carFps60`。v2.21）で再生中は 60fps（`frameMs`）。
  - **画面へ出す時刻をそろえる（v2.15）**：出す時刻（`postAtNs`。System.nanoTime）は 33.33ms ごとの決まった時刻。描くのにかかる時間の見積もり（`drawCostNs`。最近の最大に近い値）＋余裕だけ前から描き始め（`waitUntil`）、描き終えたら決まった時刻まで待ってから `unlockCanvasAndPost`。Handler は 1ms 刻みなので、少し早めに起こしてもらって `LockSupport.parkNanos` で合わせる。利用者の報告「Android Auto でスペアナがときどきカクつく」への対策（出す時刻のぶれで、スマホの中の画面の合成の区切りをまたぐフレームが出る）。まだカクつくと言われたら、`DRAW_MARGIN_NS`・`drawCostNs` の決め方、解析の間隔（`SpectrumEngine.READ_PERIOD_NS`）を見直す。
  - ハイウェイモードの画面の記録（RenderNode）は、すぐ反映したいとき（`panelInvalid`：操作・区画の変更）だけ描画スレッドでその場で描き直す（`panelGen` を進める）。新しい位置情報・1 秒ごとの描き直し（`panelStale`）は、**v2.21 から別のスレッド（`car-panel`）で裏の記録に描き**（`schedulePanelRefresh`）、できあがったら描画スレッドが表と入れ替える（`takePanelResult`。世代と区画が同じときだけ。2 枚の記録 `panelFront`・`panelBack` を交互に使うので、別のスレッドが描いている記録を同時に画面へ出すことは無い）。`PanelRenderer` は 1 つなので、描く・`hitAt`・`pageButton`・設定の反映は `panelLock` を取ってから。v2.15〜v2.20 は描き直しを描画スレッドの空き時間に行っていて、描き直しが長いと次のフレームが遅れた（起動直後は 1 秒に 1 回の処理が速いコードにならない・大きい画面は行が多い。利用者の報告「起動時・大きい画面でときどきカクつく」）。
  - **下部の切替バー（v2.21）**：`drawBar` で記録（`barNode`）に描き、区画・画面構成・エンジンの状態・案内の文・曲名・再生中か・ジャケットが変わったとき、1 秒ごと（`BAR_REFRESH_MS`）、曲名を流している間（`marqueeMoving`）だけ描き直す（v2.20 までは毎フレーム描いていた）。`ModeBarRenderer.MARQUEE_RESET_GAP_MS` は 2000ms（描き直しの間隔 1 秒より長くしないと、流す前に毎回先頭へ戻る。スマホでは v2.15 から起きていた）。
  - **画面の切り替え（v2.21）**：利用者がボタンで選んだとき（`DualMode.changedByUser`）はフェードしない。自動の切替だけ `AUTO_FADE_MS`（180ms）・`AUTO_FADE_ALPHA`（120）。スマホも同じ（`DualView.setLayout(animate = !changedByUser)`、160ms）。ハイウェイだけにしてからスペアナの解析を止めるまで 30 秒（`SPECTRUM_RELEASE_DELAY_MS`。スマホは `PlayerView.RELEASE_DELAY_MS`。スマホの音楽の View は外さず GONE にする）。
  - **確認用（v2.21）**：「車の画面の表示範囲（確認用）」（`areaInfo`）の最後に、描画の様子（fps・遅れたフレーム（描き終えたのが出す時刻より 1ms 以上後）・描く時間の平均と最大・ハイウェイ側の描き直しの時間）を出す。カクつくと言われたら、カクつく場面でこれをコピーしてもらう。
  - 車の画面に描いている間は、スマホの音楽の画面を 30fps に下げる（`PlayerView.carScreenActive`。v2.21）。
  - 「すぐ描く」は `requestFrame()`（`frameRequests` を進めて予約し直す）。フレームの処理の最後で予約するときは、描いている間に依頼が来ていないか `frameRequests` で確かめる（二重に予約しない）。
  - 描くたびに `EngineHost.latest` を読みます（スマホと車で表示がずれないように）。
- **右上のボタン（ActionStrip）**：`NavigationTemplate` では必須（1 つは必ず要る）。出し入れは Android Auto 側が行い、約 10 秒操作が無いと隠れます（アプリから時間は変えられない）。
  - **v2.18 から最小限**：利用者の指示「右上のボタンのうち、メニュー・画面切替など、ほかに出ているボタンと重複しているものは不要。それ以外も必要最小限に」（v2.17 の 1.8.0-rc01 への更新で、利用者の車でもボタンが出るようになった。800×480 では文字つきの 4 つ［画面切替］［施設］［オービス登録］［メニュー］が上の幅の 85% を占め、2 画面の音楽側の曲名を隠していた）。組み合わせは `DualCarScreen.StripKind`：画面にタッチ操作（`onClick`）が一度でも届いた車（`Prefs.carTouch`。`noteTouch` で保存。次の接続からは最初から）は**アイコンだけ 1 つ**（`iconAction`）＝高速道路（`DualMode.highwayActive`）では［オービス登録］（`ic_car_camera`）、外では［スペアナの表示］（`ic_car_spectrum`。`CarSpectrumScreen` を開く。高速道路の外ではオービスは使われないため）。タッチ操作が一度も届いていない車（タッチのできない車・ダイヤル操作の車。下部バーを押せない）は、今までどおり［画面切替］［施設］［オービス登録］［メニュー］／［ハイウェイ表示］［メニュー］。そのため、更新後の最初の接続では、画面に触れるまで前のボタンが出る（触れると `invalidate()` で 1 つになる）。「施設」（`FacilityListScreen`）は車のメニューの 1 行目に移した（下の「車のメニュー」）。ずらす量の見積もり（`stripWidthEstimate`）は、アイコン 1 つなら 72dp。確認用の「車の画面の表示範囲（確認用）」の最後の行に、いまの組み合わせとタッチ操作の確認の有無を出す。
  - 画面は常に上端から描きます。ボタンが出ている間（`onVisibleAreaChanged` の top > 0）だけ、施設一覧の列を下へずらします。
  - **隠れても表示範囲を戻してこない車がある**（v2.3 で一覧が下がったままになった）。v2.4 から `stripShownAt`（画面の表示・`onGetTemplate`・タップ・ボタン・上端が下がった通知で更新）から `STRIP_HIDE_MS`（10 秒）たったら、通知が無くても隠れたとみなして戻します。ずらす量は `animateShift` でなめらかに変えます（`PanelRenderer.topRightReserveH`）。
  - `invalidate()` はボタンの組み合わせが変わるときだけ呼んでください（呼ぶたびにボタンが出直すため）。
- **車のメニュー（`CarMenuScreen`）と、スペアナの表示を選ぶ画面（v2.14、`CarSpectrumScreen`）**：一覧は走行中に出せる 6 件まで。メニューは「前方の施設の一覧・ハイウェイの表示・スペアナの表示・再探索・一般道モード・自動切替」の 6 件で（v2.18 で 1 行目を「画面の切替」から「前方の施設の一覧」に替えた。画面の切替は下部バー、タッチできない車は右上の［画面切替］で重複するため）、「終了」は v2.14 から右上の電源のボタン（`ic_car_exit`。この画面の右上のボタンは 2 つまで・文字を出せるのは 1 つまでなので、アイコンだけ）。
  - **車の画面の決まり（v2.15。`car/CarTemplates` の先頭に全部書いてある。破ると「予期せぬエラーが発生したため終了します」で落とされる）**：①画面は最初の画面（NavigationTemplate）から 5 段まで・**5 段目は一覧（ListTemplate）にできない**、②同じ画面の中身を変えるのも 1 段と数えられる（数えられない「更新」は、一覧なら題名・行の数・各行の題名が同じとき）、③一覧・詳細の右上のボタンは 2 つまで・**文字は 1 つだけ**、④題名は空にできない、⑤画面を作る処理・押したときの処理の例外はアプリごと落ちる。画面は `CarTemplates.safe { }`・`CarTemplates.click { }` で包み、行の数・題名が変わる内容に替えるときは `CarTemplates.reopenLater`（最初の画面に戻してから開き直す）。日本メーカーの車は、段の数の制限をゆるめる仕組み（Adaptive task limits）が使えない。
  - v2.14 は「照明の色を選ぶ」（メニュー → スペアナの表示 → アナログメーター → 色の一覧）が 5 段目の一覧になって落ちた。いまは一覧を開かず、**行を押すたびに照明の色が切り替わる**（題名は「照明の色（押すたびに切り替え）」のまま、説明に「いま: ○ → 次: △」）。メニューの「一般道モード」「自動切替」は `Toggle`。施設一覧（`FacilityListScreen`）は開いたときの行の並び・題名のまま説明だけ更新し、SA/PA の切り替えは `reopenLater`。動作状態（`RunStatusScreen`）も並びを固定。
  - `CarSpectrumScreen` は 2 段：1 段目「LED バー（標準）」「カーオーディオ（3 種類）」「アナログメーター（2 種類）」「バー・曲線・ドット（4 種類）」、2 段目にそれぞれの種類（アナログメーターは「照明の色（押すたびに切り替え）」と「メーターを 1 つにする」（`Toggle`）も）。選んだら `popToRoot()` で音楽の画面に戻る。行の絵は `drawDemo` の止まった 1 枚（144×90 画素。`oneMeter` でメーターは 1 つを大きく）を `IconCompat.createWithBitmap` で付ける（`SpectrumStyle.version` が変わったら作り直す）。
  - **一覧の行の題名を `invalidate()` で書き換えない**（Android Auto では、題名が変わると「新しい画面」と数えられ、続けて出せる画面の数に限りがある）。状態はスイッチ（`Toggle`）か、別の一覧で選んで戻る形にする。
  - **下げる量（v2.6.1）**：利用者の車では、Android Auto が知らせる表示範囲の上端（`onVisibleAreaChanged` の top）がボタンの下端より小さく、v2.6 までは一覧がボタンに重なった。表示範囲の上端・安定した範囲の上端（`onStableAreaChanged`）・見積もり（`STRIP_BOTTOM_DP` = 80dp × 密度）の最大まで下げる。設定 `Prefs.stripExtra`（0/16/32dp を足す）で増やせる。実際の値は開発者向け設定の「車の画面の表示範囲（確認用）」（`DualCarScreen.areaInfo`）で見られるので、報告があればそれをもとに見積もりを直す。
- **スペアナ**：`Visualizer` を使用（v2.15 から、FFT ではなく波形 `getWaveForm` を読む。下の「解析（v2.15）」）。
  - 同じセッションに 2 つ目を付けると操作権が無く読めません。そのため、スレッドは世代番号で管理し、前のスレッドの終了を待ってから付けています。
  - 読めない状態が続いたら付け直します（ウォッチドッグ）。
  - 音声セッションを知らせないアプリ（Amazon Music など）は、`SessionProber` が新しい番号から 8 刻みでさかのぼって音の大きさを測り、探します（録音はしない）。
- **描画の軽さ**：スペアナの LED は 1 本 1 回の `drawRect`（BitmapShader）。動きは経過時間で計算します。ジャケットの縮小や色の計算は別スレッド。毎フレームの割り当てを避けてください。
- **スペアナの表示の種類（v2.5、v2.6〜v2.14 で作り直し）**：`SpectrumPainter` が 10 種類（`SpectrumStyle.VISUAL_*`：LED バー・なめらかなバー・上下対称バー `VISUAL_MIRROR`・曲線 `VISUAL_LINE`・丸い LED `VISUAL_DOTS`・アナログメーター（明るい文字盤 `VISUAL_METER`・暗い文字盤 `VISUAL_METER_DARK`）と、カーオーディオ 3 種（ブルー `VISUAL_RETRO`・ワイド `VISUAL_CA_STEREO`・イコライザー `VISUAL_CA_EQ`））を描きます。音楽の画面（スマホ・車）と設定画面の見本（`SpectrumPreviewView`）で共用。選ぶ画面・長押しの順は `VISUAL_ORDER`。
  - **名前（v2.14 で見直し）**：見た目がそのまま伝わる名前（`VISUAL_LABELS`、説明 `VISUAL_NOTES`、車の一覧などの短い名前 `VISUAL_SHORT`）。カーオーディオは色・本数、メーターは文字盤を名前に入れる。旧名（ミラー・ライン（波形）・ドット（LED マトリクス）・ステレオ・アンバー照明・ブルー照明）は使わない。色は「好きな色（カラーコード）」「虹色（低音→高音）」。
  - **v2.8：枠・表示窓は描かない**。利用者の指示で、LED 以外のすべての表示から表示窓（v2.6 の `drawPanel`・v2.7 の `drawWindow`：紫の板・枠・ガラスの映り込み）、消えている段（ブロックの表示領域）、飾り（赤い矢印・赤い点線・左右の目盛り・周波数の文字・ラインの方眼・ドットの消えている LED・にじみ）をなくし、LED と同じく背景の上にブロックだけを描く。赤・紫の色合いは見にくいと言われたので使わない：背景は全表示で LED と同じ（`screenBackground`）、ピークは `peakColor`（上の色を白に寄せた色。v2.6 のピンクの `accentFor` は削除）、ブルー照明の針は白・赤い目盛りは明るい朱色。表示窓・消えている段を戻さないこと。
  - **カーオーディオ 3 種（v2.7、`CarAudioPainter`）**：利用者が示した動画（https://x.com/lugh_cat/status/2117889896769896560 の動画 2〜4。昔の 2DIN デッキ 2 台とカセットのグラフィックイコライザーの表示）を 1 コマずつ測って再現したもの。ブルー＝20 本 × 約 30 段（v2.9 でコマを拡大して測り直した。区画の高さ ÷ 4.2 で 16〜30 段）・奥へすぼまる台形（上が下の 84%）・白いピークは v2.13 から「投げ上げたボール」：バーが上がる間はバーに乗り、バーが止まる・下がると、そのときの上向きの速さ（上限 `PEAK_LAUNCH` 0.6 高さ/秒）で少し浮いてから重力 `PEAK_GRAVITY`（10 高さ/秒²、落ちる速さの上限 `PEAK_MAX_FALL` 4）で加速して落ちる（止まる時間なし。1 段落ちるまで約 0.1 秒）。v2.11〜v2.12 は 0.35 秒止まってから 1.3 高さ/秒で落ちていて「止まっている時間が気になる」と言われた。動画の「上へ浮かんで消える」は v2.11 で「上がり続けて下がってこない」と言われてやめた。ステレオ＝9 本（動画は左右 2 本の組。v2.9 で利用者の指示により 1 本にまとめた）× 15 段＋床の段（計 16 段）・台形（74%）・段は二重線（`pattern` で段の中ほどを暗く）・下が白っぽい水色/中が水色/上が青・床の段は音が出ている帯だけ点灯（再生していないときは何も出さない）・青いピークは 0.5 秒止まってから 1.6 高さ/秒で落ちる。ブルー・ステレオは、点灯している部分だけ段の間に「もや」（`hazeColor`。段と同じ幅で、外にはみ出さない＝枠に見えない）。イコライザー＝15 本・下 45% が白・上が水色・細い線の集まり・ピークなし。動きは表示ごと（`ballistics`：上がりは速く、落ちるのは一定の速さ。v2.12 から上がり 24・24・40、落ち 3.6・3.6・6 高さ/秒（v2.10・v2.11 は 16・16・30、2.8・2.8・5）、入力の伸び 1.0・1.0・1.05 倍（v2.13 からさらに `CA_GAIN` 1.2 倍。下記）。v2.7 は上がり 6・6・20、落ち 2.2・2.3・4.5、伸び 1.1・1.1・1.2 で「遅い・高い」と言われた）。v2.11 で「少しの音でも半分以上まで上がる」と言われ、`resample` は帯の最大 55%・平均 45% を混ぜて `CA_CURVE` 乗する（小さい音は低く、拍は上まで）。v2.13 はエンジンの変更（張り付き対策）で上まで届きにくくなったので、`CA_CURVE` 1.5 → 2.0・`CA_GAIN` 1.2 倍（イコライザーは × 1.05）にして v2.12 と同じくらいの高さに合わせた。台形は平らな絵を `Matrix.setPolyToPoly` の射影変換で写し、段は画面上で等間隔になるよう位置を逆算（`uniformRows`）。色の設定が標準の青なら本物の色、ほかの色なら点灯している段だけその色。
  - v2.6 の「カーオーディオ」（利用者の写真を元にした斜めのバー・映り込み）は、v2.7 のブルーに置き換えた（保存する番号は同じ `VISUAL_RETRO`）。
  - v2.6 は利用者の写真（Kenwood の MD/CD レシーバー）に合わせて表示窓・ピンクのピークにしていたが、v2.8 でやめた（上記）。
  - **メーターの見た目（v2.14 で作り直し。動きは v2.8 のまま）**：`drawFace`（目盛り板。区画・色・設定が変わったときだけ画像に描く）は、金属の枠（`M_BEZEL`）・照明で光る文字盤（下の中央から照らす）・目盛りの弧（中心は文字盤の下の外側 `M_PIVOT_Y` 1.1、半径 `M_ARC_R` 0.83。-20〜0 は細い線、0〜+3 は太い赤）・数字（細めの字。振れ幅は `needleAngle` で ±46°。v2.13 までの ±44° と太字では -3 -2 -1 が重なりかけていた）・内側のパーセントの目盛り（小さいメーターでは省く）・「VU」・左下に BASS / TREBLE・右下に PEAK のランプ。`drawNeedle` は針（明るい文字盤は薄い影、暗い文字盤は光る針）→ 針の根元を隠す丸い台（`bridgePath`。v2.13 までは下いっぱいの黒い帯）→ ピークのランプ（+1 VU 超えで 0.3 秒）→ ガラスの映り込み。色は `MeterLook`（`updateLook`）で、照明の色（`SpectrumStyle.meterLight`：標準（明るい文字盤は電球色・暗い文字盤は青）・電球色・白・青・緑・スペアナの色）から作る。設定（`SpectrumStyle.meterLight` / `meterSingle`（1 つを大きく）/ `meterPeak`、保存は `meter_light` / `meter_single` / `meter_peak`）は、設定画面の「音楽（スペアナ）」でメーターを選んでいるときだけ出す。
  - **メーターの針（v2.8）**：`NEEDLE_K`・`NEEDLE_D`（約 38 rad/s・減衰比 0.6。約 0.05 秒で振れる）。v2.7 までは入力にバーの高さ（1 で切った値）× 1.15 を使っていて、バーはいつも上の方にあるので針が右の端に張り付いていた。v2.8 からは `PlayerRenderer` が 1 で切る前の強さ（`level`）を `draw(..., raw = level)` で渡し、`needleTarget` が「最近 `AVG_TAU`（2 秒）の dB の平均との差 ÷ ばらつき（下限 `SD_MIN` 1.2 dB）× `EXPAND`（3）＋ `CENTER_VU`（-1.5）」を VU の目盛りに写す（曲の音量・高さの設定によらない）。鳴り始めの 1 秒は平均を早く合わせる（`age`）。入力は帯の最大値 3 割・実効値 7 割（`meterInput`）。並びは `meterLayout`（v2.9 から利用者の指示でいつも 2 つ。横並びか縦積みの大きい方。v2.8 は縦長の区画で 1 つにしていて「再生すると 1 つになる」と言われた）。調整は作業用フォルダで SpectrumEngine と PlayerRenderer の計算をまねた試しの曲（EDM・ロック・バラード）で行った（右の端 1〜3%、平均 0.6 前後）。
  - **音が無いとき（v2.9）**：メーター以外は何も描かない（`SpectrumPainter.silent`。ミラーの最小のバー・中央の線もなし）。利用者の指示（再生していないときにブロックが出ないように）。
  - **解析（v2.15 で作り直し。計算は `:core` の `audio/`）**：利用者の報告「スペアナ（特に標準）の表示が、聞こえてくる周波数と合っていない」。v2.14 までは Visualizer の FFT（1024 サンプル・窓なし・結果は 1 バイトで、大きい値は半分にされ続ける）を使っていて、①低い帯が 1 帯 = FFT の 1 本（約 47Hz）で、画面の左 6 割が 47Hz〜1.4kHz を等間隔に並べた形、②強い音が広くにじむ（ベースだけの音で画面の左 7 割が光る）、だった。
    - `SpectrumEngine`：`getWaveForm` を `READ_PERIOD_NS`（12.5ms）ごとの決まった時刻に読み（スレッドは THREAD_PRIORITY_DISPLAY、`LockSupport.parkNanos`）、毎回 解析して配る（80 回/秒）。音量（`getMeasurementPeakRms`）は 1 回おき。
    - `WaveStitcher`：続けて読んだ波形の重なり（同じ値）を探してつなぎ、最大 8192 サンプルの履歴にする（見積もりのずれに近い順に探す。重なりは 48 サンプル以上。少し戻ったときは足さない。重なりが無くても、時間の見積もりが 1 回ぶんの 1.6 倍以内で、つなぎ目がなめらかなら「すぐ続きの波形」としてつなぐ（読む位置が処理 1 回分ずつ進む端末のため。実機では未確認の想定）。つながらなければその 1 回ぶんから作り直す）。診断画面（開発者向け設定 → Spectrum の診断）の「波形の読み取り」に、履歴の長さ・つなぎ直した回数・続きとしてつないだ回数が出る。**つなぎ直しが多い端末では低音の細かさが落ちる**ので、報告があればここを見る。
    - `BandAnalyzer`：帯は 48（`SpectrumEngine.BANDS`）。境目は 35Hz〜16kHz を対数で等分（幅は 解析の細かさ sr/4096 ≈ 12Hz より狭くしない。`bandEdges`）。48kHz で、帯 12 ≈ 216Hz・帯 24 ≈ 907Hz・帯 36 ≈ 3.8kHz。帯の幅に応じて窓を変える：低音は 4096 サンプル（新しい側 1024 で速く落とす左右非対称の窓。出だしへの反応を速くする）、中低音は Hann 2048、それより上は Hann 1024（少しずらした 2 回の大きい方。短い音の取りこぼし防止）。長い窓は、窓をかけてから 4 つ（2 つ）ずつ足して 1024 点の FFT にする（軽くするため。使うのは低い本だけ）。帯の値は二乗平均（8bit の目盛りの 2 乗）。
    - `SpectrumMapper`：高さの付け方は v2.13 と同じ考え方（下の「動きと高さ」）に、v2.16 で「全体の高さの自動合わせ」と「曲の音量」を足した（下の「高さと曲の音量（v2.16）」）。数字はここにある。v2.15 で変えたところ：高音の持ち上げは +2 dB/オクターブ（1kHz から。上限 +6 dB）、`SMOOTH_ATTACK` 0.9、`DYN_K` 3.4、`TOP_EXT_DB` 16、**基準（最近いちばん強い帯）より 20 dB 以上弱い帯は急に下げる**（`SHAPE_KNEE_DB`・`SHAPE_STEEP_K`。約 40 dB 下で見えなくなる）、基準より 25〜46 dB 弱い帯は上がれる高さに上限（`CAP_FROM_DB`・`GATE_BELOW_TOP_DB`）、音の無い帯は 8bit の細かさの雑音＋8 dB から出す（`GATE_MARGIN_DB`）。
    - **全体がそろって下がったときは戻す（`SpectrumMapper.commonDip`）**：Android の Visualizer（NORMALIZED）は、音声の処理 1 回分（約 10〜40ms）ごとに最大値をそろえるので、大きな音（バスドラム）の間だけ、ほかの全部の帯が同じ量だけ小さく読める。短い窓の帯のうち鳴っている帯の「いまの値 − 平均」が、そろって（幅 3 dB 以内で）1.5 dB 以上下がっていたら、その分（上限 `DIP_MAX_DB`。v2.15 は 8 dB、v2.16 から 5 dB）を戻す。帯ごとに下がり方が違うとき（楽器が止まった）は戻さない。
    - 数字の合わせ方：作業用フォルダで、楽器ごとに分けた試験用の音（バスドラム・ベース・歌・ハイハット・スネア・和音）とそれを混ぜた曲、v2.13 の調整に使った録画の音を、v2.13 の計算のまねと新しい計算の両方に通し、平均の高さ・一番上の段にいる時間・上がる／下がる速さ・動きの量がほぼ同じになるようにした（Python の試作と Kotlin の出力が一致することも確かめた）。なお、v2.13 の調整に使った利用者の録画の音は、スマホのスピーカーをマイクで拾ったもので低音が入っていなかった（低音の確認には使えない）。もっと高く・低く・速く・遅くと言われたら `SpectrumMapper` の `DYN_K`・`SHOW_ABOVE_DB`・`TOP_LEVEL`・`SMOOTH_ATTACK` と、`PlayerRenderer` の `FALL_PER_SEC` を直す。
  - **高さと曲の音量（v2.16 で作り直し。`SpectrumMapper`）**：利用者の報告「それほど大きい音でないのに上に張り付く」「曲の静かな前半とサビで強弱が変わらない」「まだ聞こえる音と合っていない」。利用者の画面録画 2 本（横画面の LED 49 本 × 18 段。作業用フォルダの `rec16/measure.py` で 1 コマずつ測った）で、v2.15 は平均の高さ 0.56〜0.61（v2.13 は 0.455）、上の 2 段にいる時間 8〜12%（左端の低音 6 本は 14〜22%）、前奏 0.44・A メロ 0.56・サビ 0.61 だった。原因は、v2.15 の調整に使った音（マイクで拾った録画の音・合成した音）より、スマホの中の実際の音の方が拍の跳ね上がりがずっと大きかったこと（録画の音から実機の統計に合う入力を作ると、上向きの振れ 1.4〜2.2 倍・低音に拍ごとの山 10〜16 dB・全体 +8 dB くらい）と、曲の音量の基準が「最近いちばん大きかった音」（18 dB 幅・1 dB/秒で下がる）で、静かな部分が続くと基準が下がって元の高さに戻っていたこと。いまの形：
    - **上向きの振れの頭打ち**：「平均からの差 × `DYN_K` 3.0」が正のときは `DYN_UP_MAX_DB` 18 ×（1 − e^(−x/18)）。`SPEC_K` 0.35 → 0.6（強い音域は高く、弱い音域は低く）。
    - **全体の高さの自動合わせ**（`autoDb`）：鳴っている帯（gate > 0.5）の位置（基準からの dB を −`SHOW_BELOW_DB`〜`SHOW_ABOVE_DB` で切った値）の平均を `AUTO_TARGET_DB` −10 に、時定数 `AUTO_TAU_SEC` 4 秒で合わせる（範囲 −24〜+10、最初 −6。無音の間も保つ）。さらに、上の 2 段あたり（`TOP_LEVEL` より上の部分の半分 `HIT_AT`）に届いた帯の割合 × `HIT_PULL_DB_PER_SEC` 25 dB/秒だけ下げる。
    - **曲の音量**（`loudnessFactor`）：`MeasurementPeakRms` の実効値と最大値（mRms・mPeak）を使う。最大値の記憶 `peakRefDb`（すぐ上がり、`PEAK_RELEASE_DB_PER_SEC` 0.1 dB/秒で下がる）との差「実効値 − 最大値の記憶」（音の詰まり具合。音量つまみによらない。いまどきの曲のサビ −8〜−10・A メロ −12〜−14・静かな前奏 −18 以下）を、基準 `loudRefDb`（最初 `LOUD_ANCHOR_DB` −9。1.5 秒の平均がこれより大きければ上がる（上限 −7）、下がるのは 0.025 dB/秒。最近の大きさが基準より 5 dB 以上小さいまま 20 秒続いたら 0.12 dB/秒。下限 −18）と比べ、基準の 1 dB 下まで 1 倍、8 dB 下で `LOUD_MIN` 0.25 倍。スマホの音量を**下げた**ときだけ `resetLoudness`（最大値の記憶を捨てる。上げたときは記憶がすぐ追従する）。測れない端末は 1 倍。診断画面の「波形の読み取り」の 2 行目に、実効値・最大・記憶・大きさ・基準・全体の上げ下げが出る。
    - 結果（同じ録画の音から作った実機に近い入力での計算）：平均の高さ 0.39〜0.49、上の 2 段にいる時間 0〜1.4%（左端の低音 6 本 0〜4.6%）、前奏 0.23・A メロ 0.36・サビ 0.44。楽器ごとの音を混ぜた試験用の曲で、楽器の音の大きさとその音域のバーの高さの相関はベース 0.38 → 0.59・歌 0.24 → 0.38・和音 0.17 → 0.63（ドラム類は 0.6〜0.8 でほぼ同じ）。Python の試作（`tune3/map17.py` の `Engine17`）と Kotlin の出力の差は平均 0.00004。
    - 調整の道具（作業用フォルダ。リポジトリには入れていない）：`tune3/rec16.py`（録画の読み込み）・`sur.py`（録画の音から低音を補った入力）・`dev17.py`（実機の統計に合う入力の当てはめ）・`try18.py`（いくつかの入力と合成した曲でまとめて比べる）・`loud19.py`（曲の部分ごとの音量）・`review16.py`（楽器ごとの合い方）。もっと高く・低く・強弱を強く・弱くと言われたら、`AUTO_TARGET_DB`・`DYN_UP_MAX_DB`・`LOUD_RANGE_DB`・`LOUD_MIN`・`LOUD_ANCHOR_DB` を直す。**実機の音（スマホの中の音）はこの作業環境では取れない**ので、報告があれば録画と診断画面の「音量の読み取り」をもらう。
  - **動きと高さ（v2.10。下の数字は v2.13 までのもの。考え方は同じで、いまの数字は `SpectrumMapper` にある）**：v2.9 で「見本のようになめらかに」と言われて時間のならし・ばねを強くしたら、v2.10 で「遅すぎてほとんど動かない」「高すぎて上に張り付く」と言われた。いまは：
    - `SpectrumEngine`（v2.13 の数字）：解析の帯は `BANDS` 48（v2.12 までは 24）。低い帯は FFT の 1 本（約 47Hz）より狭いので、どの帯も前の帯より後ろの本から読む（`edges` の補正。低いところは 1 帯 = 1 本。v2.12 までは低い 4 帯が同じ 1 本を読んで、左端の数本が同じ高さで動いていた）。帯の値の下限は `FLOOR_POW` 1（FFT の 1 目盛り。v2.12 までは -60 dB で、音の小さい高音の帯が少し鳴るたびに天井まで上がっていた）で、床から `GATE_DB` 6 dB までの帯は高さを 0〜1 倍に絞る（音の無い帯は消す。絞らないと、床にいる帯が中ほどの同じ高さで並ぶ）。帯の dB を隣の帯と軽くならし（`SMOOTH_NEIGHBOR` 0.15）、時間のならしは FFT のばらつきを抑える程度（`SMOOTH_ATTACK` 0.8・`SMOOTH_RELEASE` 0.6／25ms）。高さは「帯の最近の平均（下がるときは `BAND_AVG_SEC` 0.6 秒、上がるときは `BAND_AVG_UP_SEC` 0.25 秒で追う。v2.12 は上がるときも 0.6 秒で、急に大きくなると 1 秒近く天井に張り付いた）と全体の基準（最近いちばん大きい帯。`TOP_RELEASE_DB_PER_SEC` 10 dB/秒で下がる）の差 × `SPEC_K` 0.35 ＋ いまの値と平均の差 × `DYN_K` 3.0」を、基準の `SHOW_BELOW_DB` 32 dB 下〜`SHOW_ABOVE_DB` 10 dB 上に写して `TOP_LEVEL` 0.88 まで、10 dB 上を超えた分だけ `TOP_EXT_DB` 12 dB で残りの上（天井まで）を使い、× 強弱（`LOUD_MIN` 0.35〜1）。ずっと鳴る音は中ほど、天井はとても強い拍だけ。音量が測れない端末は強弱 1。
    - **v2.13 の調整は、利用者の画面録画（横画面の LED 49 本 × 18 段）を 1 コマずつ測った値に合わせた**。作業用フォルダで、録画の音を Visualizer と同じ形で解析するまね（`EffectVisualizer` の NORMALIZED＝音声のかたまりごとの 2 のべき乗の拡大、8bit、`Visualizer.doFft` の固定小数点の FFT（≈ 1024 点の DFT ÷ 128）、音量（`MeasurementPeakRms`）は約 0.4 秒の平均）を作り、v2.12 の計算が録画（平均 0.455・天井に届くコマ 25.9%）と合うことを確かめてから比べた（録画は 0.333 秒遅れ。録画の音は AAC で 10 kHz より上が削られていたので、高音のざわめきとハイハットを足して補った）。結果（横画面）：一番上の段にいる時間 2.4% → 0.4%（右端 5 本 13% → 0.3%）、点灯中に左端 5 本が隣と同じ高さ 85% → 17%、平均の高さ・上から 1 割の高さはほぼ同じ。
    - `PlayerRenderer.stepLevel`：上がるのは時定数 `RISE_TAU` 0.012 秒、下がるのは一定の速さ `FALL_PER_SEC` 4.0（解析の値/秒）。画面の伸び（`Layout.gain`）は v2.12 からどの配置も 1.0（v2.11 までは横画面 1.25・2 画面の横長 1.2 で、横画面だけ上に張り付いて見えた）。
    - v2.12 の調整は、利用者の縦・横のスクリーンショットのバーの高さに合わせた試しの曲（帯の dB を直接作る。FFT のばらつき・音の立ち上がり・曲の強弱。作業用フォルダの `bandsim.py`）で、天井にいる時間・上から 1 割の高さ・上がる／下がる速さを v2.11 と比べて行った（横画面の天井 3.1% → 0.6%。縦画面で上がる速さ約 1.5 倍・下がる速さ約 1.6 倍、横画面は伸びの変更を含めて約 1.2 倍）。
    - 調整は作業用フォルダで、合成した音楽（まばら・密・ピンクノイズ寄り）→ 8bit FFT（Visualizer のまね）→ エンジン → 画面の計算で、高さの分布・揺れ幅・1 フレームあたりの動き・拍の振れ幅を比べて行った。実機の FFT の大きさの違いでは高さはあまり変わらない（dB の差で決めるため）。もっと速く・遅く、高く・低くと言われたら、`FALL_PER_SEC`・`DYN_K`・`SHOW_ABOVE_DB`・`TOP_LEVEL` を直す。
  - **音楽の画面の横画面の配置（v2.10・v2.11）**：`landscapeLayout(vw)`。高さ 214 のまま、幅を画面の比率（214 × 横/縦、400〜640）に合わせ、横に長い分はスペアナ・曲名・シークを広げて操作ボタンを右に寄せる（ジャケット・文字・ボタンは伸ばさない）。v2.9 までは幅 400 固定で横に長い画面で余白が大きすぎ、v2.10 は端まで使いすぎと言われたので、v2.11 から左右の余白は幅の 4.5%（18〜28）、上 12、時間の文字も余白の内側（`Layout.timeMargin`）。
  - **LED（標準）のブロック（v2.12）**：`drawLed` はブロックの大きさと並びをどの画面でもスマホの縦画面と同じにする（段の間隔 = `segUnit`、どの配置も 5.5、点灯 72%。列の間隔 = 段の間隔 ÷ `LED_ROW_PER_COL` 0.6、隙間はその 22%）。横に広い区画は本数を増やす（`LED_MIN_COLS` 24〜`LED_MAX_COLS` 64 本。帯の間の高さ・ピークはなめらかにつなぎ、色は近い帯。v2.13 から帯は 48 なので、横画面（約 49 本）は 1 本ずつ別の帯、縦画面（24 本）は 2 つの帯の平均）。v2.11 はバーの幅から段の高さを決めていて、横画面でブロックが縦画面の 2 倍近い大きさになっていた（利用者の指摘）。
  - **24 本で描く表示（v2.13）**：なめらかなバー・ミラー・ライン・ドット・メーターは、`SpectrumPainter` の中の 24 本用の描き手（`coarse`）に、2 つの帯をまとめて（高さは平均・ピークは大きい方、メーターの入力も平均）渡して描く（見た目は v2.12 までと同じ）。見本（`drawDemo`）も同じ。LED とカーオーディオ 3 種は 48 の帯をそのまま使う。
  - **高音の雑音（v2.11）**：`SpectrumEngine` の高音の持ち上げ（4 dB/オクターブ）に上限 `TILT_MAX_DB`（+9 dB）、FFT の 1 本ごとの強さから `QUANT_NOISE_POW`（2）を引く。上限が無いと 8bit の FFT の雑音が持ち上がって、右端の数本が同じ高さで上に張り付いていた（利用者のスクリーンショット）。v2.13 で下限 `FLOOR_POW`・`GATE_DB`（上の「動きと高さ」）を足した。
  - 模様・グラデーション・メーターの目盛り板は、区画・色・種類が変わったときだけ作り直します（作り直しの判断は数値の比較。文字列のキーを毎フレーム作らない）。目盛り板の古い画像は `recycle()` しない（描画中の画面が使っていることがある）。
  - **再生ボタン・再生位置のバーの色（v2.15）**：色の設定が「ジャケットの色」（`THEME_ART`）のときは、`PlayerRenderer.updateAccent` が、スペアナのバーと同じ色（`artBarReady` → `gradientFor` の上の色）を使う（それまでは別の抽出 `extractAccent` で、スペアナと違う色になることがあった。利用者の報告）。ほかの色の設定では、これまでどおり `extractAccent` の淡い色。
  - 色は `SpectrumStyle.colorsFor`（帯ごとの下・上の色）→ `painter.setColors`。決まった色は `fixedColors`、ジャケットの色・カラーコードは `gradientFor`（その色を中ほどに、下を濃く・上を明るく、色合いを少しずらす）。ジャケットの代表色は `ArtPalette.dominant`（色合い 24 区分の重み付き。白黒は銀色）をジャケットの別スレッドで求めます。
  - 保存する番号（色 `bar_theme` の 0〜5、表示 `bar_visual`）は前の版と互換にしてあります。番号を並べ替えないでください（選ぶ画面の並びは `PICKER_ORDER`）。
  - 音楽の画面でスペアナを長押し（`PlayerView.onSpectrumLongPress`）すると表示の種類を順に切り替えます（20 回タップの数には入れない）。
- **音楽の画面の配置（v2.6）**：スマホの縦画面（`portraitLayout`）は、**ジャケットの下にスペアナを置き、重ねません**（v2.5 まではジャケットの下半分に重ねていて、表示窓・消えている段がジャケットに被った）。ジャケットの大きさは区画の高さの約 56%。
- **2 画面の音楽の側（v2.17 で作り直し。`splitLayout(vh, guide, overlay)`）**：利用者の報告「2 画面でマップの案内を出すと、スペアナも案内の帯もとても小さい（特に Android Auto）」と参考の写真（車載のオーディオの表示: ジャケットに幅の広いバーを重ねる）。v2.16 までは 800×480 の車の 2 画面で、帯の文字が約 12px、スペアナの高さが約 80px だった。いまは:
  - 案内の帯は区画のいちばん上に横いっぱい（`Layout.guide`。高さは区画の 19%・52〜104）。背の高い帯は `drawGuidanceTall`（距離を高さの 34%、案内の文を 20.5% で 2 行まで。空白で折り返す `fitCut`）。距離の読めない案内（「東に進む」など）は、案内の文そのものを大きく、アプリの名前を小さく（v2.17.1。v2.17 まではアプリの名前を大きく出していた）。
  - **案内中も文字は 3 行（v2.17.1）**：利用者の報告「2 画面で案内を出すと曲名しか出ない。アルバム名・アーティスト名も（小さくしないで、比率は変えないで）」。縦長の区画（車の 2 画面）は 3 行に戻すだけ（スペアナが約 173 に）。横長の区画（`vh` < 380。スマホの横画面の 2 画面など）は `splitWideGuide`：上に案内の帯（区画の高さの 15.5%・40〜60。1 行の帯）、中段にジャケット（左）とスペアナ（`OVERLAY_FROM_WIDE` 25% から重ねて横いっぱい。メーターは重ねずジャケットの右）、下に 3 行の文字（左。22・17）と操作ボタン（右。再生 66×42・前後 36）、いちばん下に再生位置のバー。全画面の横の配置（`landscapeLayout`）と同じ形。スマホの横画面の 2 画面でスペアナの高さは 85（v2.17 は 84）。
  - スペアナはジャケットの上から `OVERLAY_FROM`（32%）の位置から下へ、横いっぱい・操作ボタンの上まで（`Layout.overlay`）。重なる部分のジャケットは下へ行くほど少し暗くする（`drawArtShade`。最大 43%。枠・板は描かない）。縦長の区画（`vh` ≥ 380。車の 2 画面）はジャケットを中央に（区画の中段の 78%・300 まで）、横長の区画はジャケットを左（170 まで）・文字を右。
  - **v2.18（下部バーをハイウェイ側だけにして音楽側が高くなった）**：案内を出すときは、`vh` が 480 未満なら縦長でも `splitWideGuide` を使う（縦長の並びに 2 行の帯と 3 行の文字を足すとスペアナが約 105 しか残らない。利用者の車の `vh` 429 で `splitWideGuide` なら帯 75（2 行）・ジャケット 195・スペアナ 183）。`splitWideGuide` は `vh` 380〜440 で `k` = 0〜1 として、帯（15.5% → 18%、上限 60 → 80）・文字（22・17 → 24・18.5）・操作ボタン・ジャケットの上限（170 → 200）を大きくする（`vh` 380 未満は v2.17.1 と同じ）。メーターの縦の並び（ジャケットの下にメーター 2 つ）は中段の高さ 260 以上から（v2.17.1 は 230。利用者の車の 235 では、左にジャケット・右にメーター 2 つの方が大きい）。
  - アナログメーター（`SpectrumStyle.isMeter`）は重ねない（v2.16 までの並び。案内の帯の扱いだけ新しい）。
  - 案内の有無・メーターかどうかで 4 通りの配置を `splitCaches` に持つ。全画面（`landscapeLayout`・`portraitLayout`）は今までどおり、スペアナの区画の上を帯にする（`guideSplit`）。
- **渋滞情報（v2.23 で見直し）**：利用者の報告「TomTom の設定で渋滞区間をいくつか通過したが、どれも渋滞表示が無かった（案内板には何 km も手前から出ていた）。減速したときに赤が出た」（赤は自車の速さからの推定）。原因は ①TomTom の「事故・渋滞の一覧」（Incident Details v5）しか使っておらず、流れ（速さ）を見ていなかった、②道路への照合の許容 18m が厳しかった、③JCT で路線が変わっても次の取得まで取り直さなかった。いまは:
  - `TomTomTrafficProvider`（`core/traffic/Providers.kt`）が 2 つを組み合わせる。一覧（無料枠 月 2,500 回）は `INCIDENT_REUSE_MS`（4.5 分）の間は前回の結果（全件を覚えておき、問い合わせのたびに経路の近く 150m で絞る）を使い回す（3 分ごとの取得では 1 回おき。前回の範囲（bbox）にいまの経路の先 60km が入っているときだけ）。取得できなければ 15 分まで前回の結果。流れは `TomTomFlowTiles`：前方 `DEFAULT_FLOW_RANGE_M`（40km。通信量を抑える設定で 25km）にかかる z12 のタイル（約 8km 四方、6〜10 枚、上限 20）を `https://api.tomtom.com/traffic/map/4/tile/flow/relative/{z}/{x}/{y}.pbf`（`roadTypes=[0,1,2,3]`・`tags=[...]` つき。400 なら付けずに読み直し）で読み、`traffic_level`（0〜1。1.5 を超えたら km/h とみなして 80 で割る）が 0.45 未満を JAM、0.7 未満を SLOW、0.9 未満を FLOW（到着予定だけ）、経路から 60m 以内の線だけ残す（`RouteCorridor`）。`road_closure` の線は使わない（通行止めは一覧の方）。タイルが 401/403/429 なら 30 分（`TILE_BLOCK_MS`）は `TomTomFlowSegments`（Flow Segment Data。前方 30km の決まった 9 地点、confidence 0.5 未満は使わない）に切り替える。どちらか片方だけ取れたら取れた分を使い、`TrafficData.warning` → `trafficMessage`（「渋滞情報: 道路の流れを取得できません（HTTP 403）」など）。**タイルの属性の名前・値の意味（traffic_level・road_closure）は TomTom の資料による想定で、実物では未確認**。開発者向け設定の「渋滞情報（確認用）」に、タイルの枚数・線の数・値の範囲・（値が無いときは）層と属性の名前が出るので、報告があればそれで直す。無料枠は資料によって食い違う（タイル 月 200K と 2.5K の両方の記述があった）。
  - 照合（`TrafficMapper.annotate`）：許容 `MATCH_DIST_M` 25m。TomTom は順向きと逆向き（分離された車線だけ）の両方で照合し、両方載るときは「逆向きの中央値の距離が順向きの半分未満で 5m 以上近い」ときだけ逆向き（線が実際に重なっている車線）。`EdgeTraffic.matched` は、どこかの車線に載った情報。
  - 表示：`TrafficKind.SLOW` は「混雑」（橙）。`FacilityView.slowBeforeM`（混雑の長さ）と `jamBeforeM`（渋滞だけ）を分けた。`TrafficView.nextJamSlowOnly`（次の渋滞の範囲に JAM が無い）なら、パネル・下のバー・音声案内（1km 以上のときだけ）で「混雑」。`TrafficView.events` は事故・工事などだけ（v2.23 から渋滞は入れない。流れの細かい区間で事故が押し出されないように）。
  - 確認用：`TrafficData.notes`（取得元ごとの件数）＋エンジンの `matchDiag`（一覧の渋滞・事故、流れの渋滞・やや遅い区間ごとに「進む車線に／ほかの車線や道路／道路と合わない」）＋`aheadDiag`（前方の渋滞・混雑 6 件）を `TrafficView.diag` に入れ、開発者向け設定の「渋滞情報（確認用）」（コピー・今すぐ取得）で見る。
  - `TrafficUpdater`：取得元の部品を使い回す（`cachedProvider`。TomTom の一覧の使い回しのため）。前回の取得から 60 秒たっていて、30 秒ごとに、いまの前方経路の先 5km が前回の問い合わせの経路から 150m 以上離れていたら取り直す（`leftQueriedRoute`）。
  - テストは `TomTomFlowTest`（タイルはテストの中で仕様どおりに作る）。
- **Google マップのナビ連携（v2.5）**：`MediaListenerService`（通知へのアクセス）が受け取った通知を `NotificationHooks` で `nav/NavNotifications` へ渡し、Google マップの「実行中」の通知から文字（extras と独自の表示 RemoteViews を組み立てた文字）を集めて `NavText.parse` で距離と案内の文にします（1.5 秒にまとめて読む。読み取り待ちは通知ごとに最新の 1 件）。
  - **案内中だけ・ほかのナビアプリ（v2.16）**：利用者の報告「Android Auto につなぐと、案内を始めていないのに『Google マップは運転モード』の帯が出る」。`NavText`（v2.16 から `:core` の `route/`）が案内かどうか（`Parsed.guidance`）も決める：案内地点までの距離が読めれば案内（題名・距離だけの部品・距離で始まる部品「300m先 …」）。読めなければ、曲がる方向・出口・分岐・方面・○○IC/JCT などの言葉（`MANEUVER`・`ROAD_POINT`）があり、案内を始めていないときの言葉（`NOT_GUIDANCE`：運転モード・ナビを開始・ダウンロード・位置情報を共有 など）が無いときだけ案内。案内でない通知は使わず、案内中だった通知（`activeKey`）が案内でなくなったら `CLEAR_AFTER_MS` 6 秒で消す。読む通知は、`NavNotifications.APPS`（Google マップ・Google マップ Go・Yahoo!カーナビ `jp.co.yahoo.android.apps.navi`・moviLink `jp.co.toyotaconnected.tlbsapp`・カーナビタイム `com.navitime.local.carnavitime`・ドライブサポーター `com.navitime.local.navitimedrive`・トラックカーナビ・COCCHi `jp.pioneer.cocchi.android`・Yahoo!マップ・Waze）か、通知の種類が `CATEGORY_NAVIGATION` の「実行中」の通知（このアプリ自身の通知は除く）。案内中のアプリの通知が `KEEP_ACTIVE_MS` 15 秒以内に更新されていれば、ほかのアプリの案内には切り替えない。帯・施設の詳細・設定の状態にはアプリの名前（`Guidance.source`・`NavView.source`）を出し、帯のタップはそのアプリを開く。**Google マップ以外のアプリが案内中にどんな通知を出すかは未確認**（パッケージ名は Web の情報で確かめただけ）。開発者向け設定の「ナビアプリの連携（確認用）」に、アプリの名前・判定（案内として扱ったか・理由）が出るので、報告があればそのコピーで `NavText` の言葉を直す。
  - `EngineHost.setNavInstruction` → `HighwayEngine.setNavInstruction`。案内の文が変わったら前方経路を作り直し、`buildRoute` で `NavGuide.plan`（JCT の乗り換え先を `NavForkChooser` で選び直す）→ `NavGuide.match`（降りる IC）。降りる IC より先の施設は一覧に出しません。結果は `FacilityView.navExit` / `navNote` と `HighwaySnapshot.nav`（`NavView`）。
  - 照合は文を解釈せず、前方経路の施設名・分岐の先の道路名と路線番号・ランプの行き先が案内の文に含まれるかで決めます（言い回しの違いに強くするため）。通知の実際の形は実機で未確認なので、開発者向け設定の「ナビアプリの連携（確認用）」（v2.16 で名前を変更）で受け取った文字（部品の名前つき）を見てもらい、合わない言い回しがあれば `NavText` / `NavGuide` を直してください。
  - **Android Auto の画面で案内しているとき（v2.23）**：利用者の報告「スマホで案内しているときは出るが、Android Auto の画面の Google マップで案内しているときは出ない」。車の画面で案内しているとき、スマホには「運転モード」などの実行中の通知が出たままで、次の案内は別の通知（車の画面に出す案内の通知など）で届くことがある、と考えて、①読む通知を「知っているナビのアプリ（`APPS`）・Android Auto（`AUTO_PKG` = `com.google.android.projection.gearhead`）・種類が `CATEGORY_NAVIGATION`」の**実行中でないものにも**広げた（実行中でない通知と Android Auto の通知は、距離と `NavText.hasManeuver` の両方があるときだけ案内）、②`texts` で入れ子の Bundle（`androidx.car.app.EXTENSIONS` の `content_title`・`content_text`（Car App Library の CarAppExtender。Android Auto のナビのアプリは、ほかのアプリが前にあるとき案内をこの形の通知で出す決まり）、`android.car.EXTENSIONS`、`android.wearable.EXTENSIONS` のページ）を 3 段までたどり（`nested`。名前は「car:content_title」「wear:page:title」。`TEXT_KEYS`・`SKIP_KEYS` で文字らしい項目だけ）、`tickerText`・`headsUpContentView`、ほかに文字が無いときだけ `publicVersion` も読む。`NavText.isTitle` は「:title」「content_title」で終わる名前も題名として距離を読む、③案内の通知が消えても `CLEAR_AFTER_MS`（6 秒）待ってから消す、④確認用に最近の通知 15 件（`recentReport`。時刻・アプリ・実行中か・種類・チャンネル・番号・判定・部品）。**Google マップが車の画面で案内しているときにスマホへ何を出すかは未確認**。まだ出ないと言われたら、案内中の「最近受け取ったナビの通知（15 件）」のコピーをもらう（通知に案内が無ければ、通知からは読めない）。`APPS` に HERE WeGo・Sygic・TomTom GO・OsmAnd・Magic Earth を足した。
  - **案内を出し続ける（v2.23.2）**：利用者の実機の記録で、Android Auto で Google マップが案内しているとき、このアプリに切り替えるとスマホに案内の通知（title「東に進む」・subText「20:56 着」・`car:text`「0 m」・`car:sub_text`「到着時刻: 20:56」）が一度出て数秒で消えると分かった（v2.23 は消えて 6 秒後に帯を消していた・読み取り待ちのうちに消えた通知は捨てていた）。いまは:
    - `onRemoved` は読み取り待ちの通知を捨てず（`removedWhilePending`）、読んでから `handleRemoved`。
    - 案内中の通知が消えた・案内でない内容に変わったとき、`EngineHost.carConnected` か、その通知が実行中でない・`car:` の部品つき（`activeTransient`）なら `startHold`（`held`）。それ以外（スマホだけ）は `scheduleClear`（6 秒）。
    - 出し続けている間は `tick`（1 秒ごと）で `EngineHost.latest.speedKmh` を足して `traveledM` を増やし、帯の距離を減らす（10m 単位）。案内地点を `PASSED_M`（150m）過ぎた・距離の無い案内のまま `NO_DIST_STALE_M`（800m）走ったら、エンジンの経路合わせから外す（`staleNoted`）。帯は v2.23.2 では「案内中・HH:mm 着」だったが、v2.24 から道なりの表示（下の「案内地点を過ぎたあと」）。
    - やめる（`checkHold`）：到着予定時刻（`NavText.etaOf` →`etaWallMs`）＋10 分・到着予定が分からず 45 分・「目的地/到着」の案内地点を 100m 過ぎた・車とのつながりが切れて 60 秒。出し続けている間に同じアプリが案内中でない通知（`NavText.isNotGuidance`：運転モード・ナビを開始など）を出したら 6 秒で消す。新しい案内が来たら `held` を解く。
    - 距離 5m 未満（「0 m」）は距離なし（`MIN_DIST_M`）。
    - **目的地だけの案内（`statusOnly`）**：Yahoo!カーナビの通知は題名＝目的地・本文「バックグランド時の案内：ON」で、次の案内が無い。`NavText.statusOf` で目的地を取り、ほかの案内を出していないときだけ帯に「目的地 ○○」（エンジンには渡さない。目的地の名前を出口と取り違えないため）。moviLink の通知は「位置情報取得中／ナビ利用中の為、位置情報を取得しています」だけで、出せるものが無い。
    - 確認用の記録（`recentReport`）は 30 件、同じ通知・同じ内容は回数をまとめ（新しい方 6 件の中）、消えた通知（`消えた:`）と判断（`event`：出し続けます・消す予定・消しました・案内地点を過ぎました）も入れる。
    - **まだ未確認**：Android Auto で案内中、Google マップが曲がるたびに案内の通知を出すか（出なければ、案内地点を過ぎたあとは下の「道なりの表示」のまま）。Yahoo!カーナビ・moviLink を Android Auto で案内させたまま、このアプリを前に出したときに、Android Auto の決まり（ほかのアプリが前のときは案内を通知で出す）どおりの通知が出るか。
  - **案内地点を過ぎたあと（v2.24）**：利用者の報告「Google マップで案内中、数 km 直進が続く場面で『案内中』だけになった（あと何 km 直進などの表示もない）。Google マップに切り替えて戻ると『○○まで直進』と距離が出た」。Android Auto で案内中、このアプリが前にある間は、Google マップは切り替えたときと曲がる場所が近づいたときにだけ案内の通知を出す（と考えられる）ので、曲がったあとの長い直進の間は次の通知が来ない。v2.23.2 は案内地点を過ぎると「案内中・20:56 着」とだけ出していた。いまは:
    - `followMode()`（`held` か `activeTransient`（すぐ消える通知）で、`stale()`）なら、`NavFollow.banner(freshSnapshot(), etaText())` を帯に出す。エンジンが `ON_HIGHWAY` なら `NavFollow.nextPoint`（前方の施設のうち、100m より先・100km 以内の最初の JCT か出口のある IC（スマート IC を含む。SA・PA・料金所・`noExit` は飛ばす））で「○○IC まで道なり」と距離（施設の `distanceM`。1 秒ごとに更新、10m 単位）。それ以外は「道なりに進む」（到着予定が分かれば「・20:56 着」）。矢印は文から（「道なり」→ まっすぐ）。次の案内の通知が来たらそれに替わる。スマホだけで案内しているときの「実行中」の通知（数秒ごとに出し直される）では使わない。
    - 「0 m」の案内（`MIN_DIST_M` 未満）: 出発のときの方角の案内（`NavFollow.isHeadingStep`：「東に進む」「国道1号を北西に進む」「Head east」）は距離なしで `NO_DIST_STALE_M`（800m）、ほかの案内は「いまがその地点」（`atPoint`）で `PASSED_M`（150m）走ったら古い。
    - 目的地（「目的地」「到着」）の案内のまま古くなったら、道なりにせず消す（`destinationStep`）。
    - 残りの距離を減らす車の速さは、`EngineHost.latest` が 10 秒以内（`SNAPSHOT_FRESH_MS`。`wallTimeMs` で判断）のときだけ（`latest` はエンジンが止まっても残るので、v2.23.2 までは古い速さで減らし続けることがあった）。
    - 確認用: 「最後に受け取ったナビの通知」の「ナビ中」に、道なりの表示を出しているか（`following`・`followText`）。記録（30 件）の判断に「案内地点を過ぎました（次の案内が来るまで「…」を出します）」。テストは `NavFollowTest`。
    - 一般道で次に曲がる場所までの距離は、通知が来ない限り分からない（地図データは高速道路と主要バイパスだけ）。
  - このアプリは Android Auto の `NavigationManager.navigationStarted()` を呼びません（呼ぶと、ナビ中のほかのアプリ（Google マップ）のナビが止められる可能性がある）。ナビ連携のため、今後も呼ばないでください。
  - **音楽の画面の案内の帯（v2.6）**：`NavNotifications` が読んだ案内を `com.example.spectrum.Guidance` に入れ（`Prefs.navBanner`。経路合わせ `Prefs.navSync` とは別にオン・オフ）、`PlayerRenderer` がスペアナの区画の上を帯にして描きます（`guideSplit`・`drawGuidance`。一般道でも、スマホ・車の両方）。矢印は通知の大きなアイコン（1 色の図形なら白くする `maneuverIcon`）、無ければ案内の文から `Guidance.arrowFor` で推定して描く。帯のタップはスマホだけ、案内を出しているナビのアプリを開く（`PlayerView.onGuideTap` → `NavNotifications.openNavApp`）。`NavNotifications.install` はエンジンの起動・`MainActivity`・`HighwayCarAppService` のどこから呼んでもよい（エンジンが動いていなくても帯を出すため）。
- **再生位置のバー（v2.14）**：スマホはバーに触れたら指に合わせて動かし（`PlayerView` → `PlayerRenderer.isSeekAt` / `scrubTo` / `endScrub`。動かしている間は丸いつまみと、上に移る先の時刻の吹き出し）、離した位置へ `NowPlaying.seekToFraction`。v2.13 までは離したときだけ位置が変わっていた。`seekToFraction` は移る先（`pendingSeekMs`）を覚え、音楽アプリが新しい位置を知らせる（`PlaybackState.lastPositionUpdateTime` が新しくなる）まで最大 2 秒はその位置を表示する（一瞬前の位置に戻って見えないように）。車の画面はタップで移る（引きずりの開始位置が分からないため）。
- **下のバーの曲名（v2.15）**：ハイウェイだけの表示のとき、`ModeBarRenderer.drawNowPlaying` が曲名・アーティスト名を出す。収まらないときは音楽の画面と同じ動きで流す（`drawMarquee`：先頭で 3 秒 → 文字の大きさ × 2 倍/秒で右から左 → 末尾で 1.5 秒 → 先頭へ）。流している最中は `marqueeMoving`（車は 30fps で描く・スマホは `postInvalidateOnAnimation`）、止まっている間は `marqueeWaitMs` 後に描き直す。
- **Android Auto の切断後の常駐（v2.15）**：`HighwaySession.onDestroy`（最後の接続が終わったとき）→ `CarAutoStop.onCarDisconnected`。判定時間（`Prefs.carStopAfter`：3 分・10 分・終了しない）たっても、車がつながり直さず、スマホの画面（`AppPresence.phoneVisible`。Activity の数を数える）でも開いていなければ、`TrackingService.stop` とエンジンの停止。判定は `core` の `DisconnectPolicy`（高速道路を 20km/h 以上で走行中は待つ）。時間は、メインスレッドのタイマー・エンジンの状態が届くたび（`TrackingService` の `listener`）・アラーム（`setAndAllowWhileIdle`。`TrackingService` が受信）の 3 通りで確かめる（スマホが眠るとタイマーが進まないため）。車のメニューの電源のボタンは `CarAutoStop.exitRequested` を立ててから `finishCarApp()`（すぐ止める）。確認用：開発者向け設定の「接続が切れたあとの終了（確認用）」。
- **再生ボタン（v2.11）**：`NowPlaying.playPause` の再生は `requestPlay`：送ったあと 0.7 秒で再生が始まったか確かめ（`playingNow`：覚えているセッション・`MediaTracker.anyPlaying`・`AudioManager.isMusicActive`）、始まっていなければ ① `MediaTracker.pick` して送り直す＋メディアキーの PLAY → ② 通知の「再生」ボタン（`MediaListenerService.pressPlayAction`。名前で「再生」を探し「一時停止」は押さない）→ ③ `MediaResumer.play(resumeOnly = true)`。どれも「再生」だけ（切り替えを送らない）。一時停止を押したら `playRequest` を進めて確かめをやめる。`MediaTracker` はセッションが終わったら通知の控え（`notifControllers`）からも外す。利用者の報告：一時停止してしばらくたつと再生ボタンが効かない（曲情報は出たまま、通知からは再生できる）。
- **電池**：`PowerPolicy` が GPS の間隔とセンサーの ON/OFF を決めます（高速道路上・近く・デモ・設定で節約オフのときは常に毎秒）。
- **位置と速度（v2.24）**：利用者の報告「開けた場所でも GPS 受信と推測航法が 1 秒ごとに切り替わり続ける。GPS か車速信号で安定して速度を出して。電池の消費が増える制御は入れずに」。原因は、測位の古さを**測位した時刻**（`GpsFix.timeNanos` = `loc.elapsedRealtimeNanos`）から数えていたこと（スマホに届くのは 1〜1.5 秒あと。1Hz でも届く直前に `drStartAfterSec` 2.2 秒を超えた）。`onVehicleLocation` も測位した時刻で比べていて、車の GPS は 3 回に 1 回しか使われなかった。いまは:
  - `GpsFix.receivedNanos`（`LocationInput.toFix` が受け取った時刻を入れる）・`fromVehicle`。`engine/GpsReception` が、届いた時刻・届く間隔（`intervalSec`）・遅れ（スマホの測位だけ。`latencySec`）を数える。途切れた（`lost`）とみなすのは、最後のよい測位が届いてから `timeoutSec`（間隔 × 2 ＋ 0.6 秒、2.6〜6 秒。`EngineConfig.drStartAfterSec` 2.6 が下限）を過ぎたとき。エンジンの tick が止まっていた（前回の tick から 1 秒以上かつ普段の 3 倍以上あいた `stalled`）ときは数えない（`stallSkips`）。
  - 推測航法は `gpsReception.update` が lost のときだけ始める。表示（`HighwaySnapshot.deadReckoning`・方位の「ジャイロ」）は lost が 1 秒（`DR_SHOW_AFTER_SEC`）続いてから。速度の出どころ（車速信号・GPS・推定）の表示は 3 秒（`SPEED_SOURCE_HOLD_NS`）続いてから切り替える（`stableSpeedSource`）。
  - `SpeedFilter`：速度の履歴（80ms ごと 48 件）を持ち、遅れて届いた GPS の速度は**測位した時刻の速度**と比べて直す（`updateSpeed(..., measuredAt)`。位置から出した速度は 2 点の中ほどの時刻）。車速信号が新しく（`VehicleState.speedFresh`。古いとみなす時間は届く間隔 × 3 ＋ 0.5 秒、1.5〜5 秒）、倍率を 30 秒以上学んだら、GPS の速度の σ を 3 倍 ＋ 0.5 にする（車速信号が主）。倍率の学習は、GPS の速度が落ち着いている（0.5〜2.5 秒の間の変化が 0.3 m/s² 未満）ときだけ。車両ジャイロの新しさ（`VehicleYawCalibrator.fresh`）も届く間隔から決める。
  - 車の GPS（`onVehicleLocation`）は、スマホの測位が `timeoutSec` 届いていなければいつも使う（`phoneStale`）。
  - **GPS の間隔・センサーの使い方（`PowerPolicy`）は変えていない**（電池は増えない。届いた測位の扱いだけ）。
  - 状態の表示（`PanelRenderer.drawChips`）：「GPS ±」は `gpsAgeSec` が 8 秒未満の間（推測航法に入るまで）。車の GPS なら「車の GPS ±」（`HighwaySnapshot.gpsFromVehicle`）。
  - 確認用：開発者向け設定の「位置と速度（確認用）」（`EngineHost.positionReport` → `HighwayEngine.positionReport`：GPS の状態・間隔と遅れ・途切れたとみなす時間と回数・止まっていた tick・測位の数・最後の測位・車速信号の間隔と数・速度と出どころ・遅れの補正、衛星の数・電池の節約の段階）。まだ切り替わると言われたら、その場面のコピーをもらう。
  - テストは `GpsStabilityTest`（`TraceSimulator` の `SimParams.gpsLatencySec`・`gpsLatencyJitterSec`・`vehicleSpeedJitterSec` で遅れ・揺らぎを作る。既定 0 で、ほかのテストの入力は変わらない）。1.3 ± 0.45 秒の遅れで、直す前の決まりなら 1,600 回以上の tick が「途切れた」になる入力で 0 回。
- **更新と設定の引き継ぎ（v2.19）**：利用者の指示「Play ストアで公開するので、Play ストアと APK のどちらで入れて更新しても、API キー・オービスのファイル・Shizuku の権限・スペアナなどの設定が引き継がれるように」。
  - 保存場所：設定は SharedPreferences の `highway_mode`（`Prefs`。API キー `traffic_key_<取得元>` もここ）と `spectrum`（`SpectrumStyle`・`ShizukuHelper`・`MediaResumer` など）、登録したオービスは `files/user_cameras.csv`（`UserCameraStore`）。地図データ（`files/hwdb`）・キャッシュ（`files/tiles`）・`spectrum_audio_sessions` は端末ごと。**同じアプリ ID・同じ署名の更新では全部残る**。消えるのはアンインストール（Play ストアの版はアプリ署名鍵、build-app の APK はアップロード鍵で署名されるので、両者の切り替えはアンインストールが要る）。
  - ①自動バックアップ：`android:allowBackup="true"`（v2.18 までは false）、`res/xml/backup_rules.xml`（Android 11 以前）・`data_extraction_rules.xml`（12 以降。クラウドと機種変更の移行）で、上の 2 つの設定ファイルと `user_cameras.csv` だけを入れる（ほかは入れない）。**端末内に新しく保存するものを増やしたら、ここに入れるか決める**。
  - ②設定の書き出し・読み込み：設定画面の「設定の引き継ぎ」（`SettingsActivity.buildBackup`）→ `data/SettingsBackup`（`collect`・`write`・`read`・`apply`）→ `core/backup/SettingsArchive`（JSON。`{"app":"spectrum-highway","format":1,...,"prefs":{ファイル:{項目:{type,value}}},"cameras":CSV}`。値は型つき、小数は文字列。知らない項目は読み飛ばし、新しい `format` は読まない）。API キーは書き出すときに含めないこともできる（`withoutSecrets`）。読み込みは、設定はファイルの内容に置き換え（ファイルに API キーが無ければ、いまのキーを残す）、オービスは足す（同じ地点は足さない）。端末ごとの一時的な項目（`SettingsBackup.LOCAL_ONLY`：`hwdb_last_check`・`hwdb_available`・`auto_hint_shown_for`・`dump_notice_shown_for`）は書き出さない。**設定の項目の名前を変えるときは、古いファイル・バックアップからの読み込みでも困らないようにする**（古い名前も読む）。テストは `SettingsArchiveTest`。
  - ③Shizuku の「音声の読み取り」（DUMP 権限）：許可できたら `spectrum` の `dump_wanted` を立てる（バックアップ・書き出しにも入る）。起動時（`MainActivity.onStart`・`HighwayCarAppService.onCreate`）に `ShizukuHelper.restoreIfNeeded`：DUMP が外れていて、Shizuku が動いていて、このアプリの Shizuku の許可が残っていれば、黙って `pm grant` で取り直す（Shizuku の接続は遅れて届くので 0.5・3・8 秒後に確かめる）。取り直せず、以前に許可していたら、スマホの画面で `SettingsDialogs.showDumpLost`（同じ版では 1 回だけ。`dump_notice_shown_for`）。Shizuku の許可そのものはファイル・バックアップで移せない（入れ直すと消える）。
  - Play ストアの版に上書きできる APK が要るときは、Play Console の App Bundle Explorer の「署名済みのユニバーサル APK」（README の「更新と設定の引き継ぎ」）。build-app の APK どうしは同じアップロード鍵なので上書きで更新できる（鍵が無いとデバッグ鍵になり、ビルドのたびに変わる）。
- **Google Play での公開の準備（v2.20）**：利用者の指示「参考の記事（新規アプリを Google Play で公開するまでの流れ）を見て、公開にあたって追加・修正したほうがいい点を直して（難読化など）。プライバシーポリシーの URL とデータ セーフティの申告も」。Play Console に入力する内容と公開の流れは **`docs/PLAY_CONSOLE.md`**（データ セーフティの回答・常駐サービスの申告の文・コンテンツのレーティング・ストアの説明文の下書き・個人アカウントの 12 人／14 日のテスト・Android Auto の審査）。
  - R8：公開版は前から `isMinifyEnabled = true`。v2.20 で `isShrinkResources = true`、`proguard-rules.pro` で `Log.v/d/i` を消す（`-assumenosideeffects`。警告・エラーは残す）・行番号を残す。`mapping.txt` は AAB に入り（Play Console が自動で使う）、build-app の成果物にも入れる。リソースを名前で探す処理（`getIdentifier`）は使っていない。反射は Shizuku の `newProcess` だけ（規則で残す）。
  - 目立つ開示：`MainActivity.showDisclosure`。足りない権限があり、`LocalState.disclosureVersion` が `DISCLOSURE_VERSION` 未満なら、権限の確認の前に「このアプリが使う情報と権限」を出す（「同意して続ける」で確認へ、「あとで」でこの起動の間は出さない）。前の版から更新して権限がそろっている人には出さない。**説明の内容を変えたら `DISCLOSURE_VERSION` を上げる**（v2.23.1 で 2。地図データに無い地域の地図を Overpass から取ると、おおよその位置が伝わることを足した）。設定の「このアプリについて」の説明も、端末の外へ送るもの（渋滞情報の問い合わせ・地図の取得）を PRIVACY.md と同じにする（v2.23.0 までは「位置情報は外へ送らない」と書いていた）。`LocalState`（SharedPreferences `local_state`）はこのインストールだけの状態で、バックアップ・書き出しに入れない。
  - プライバシーポリシー：`BuildConfig.PRIVACY_POLICY_URL`（Gradle の `-Papp.privacyUrl`。build-app・build-hwdb はリポジトリ変数 `PRIVACY_URL`、無ければ `https://github.com/<リポジトリ>/blob/main/docs/PRIVACY.md`）を `SettingsDialogs.openPrivacyPolicy` で開く（設定の「その他」・最初の説明・「このアプリについて」）。`docs/PRIVACY.md` を変えたら最終更新日も直す。**新しく端末の外へ送る情報・権限を増やしたら、PRIVACY.md と `docs/PLAY_CONSOLE.md` のデータ セーフティの回答も直す**。
  - アプリ内アップデート・レビュー（`play/PlayFeatures`。`com.google.android.play:app-update`・`review`）：`MainActivity.onStart` から少し待って確かめる。アップデートは Google Play に新しい版が出て `UPDATE_STALE_DAYS`（2）日たったら FLEXIBLE で勧め（1 日 1 回）、ダウンロードが終わったら再起動して更新するかを聞く。レビューは高速道路に入った回数（`Prefs.highwayTrips`。`DualMode` が数える）が 3 回以上・使い始めて 3 日以上で 1 回、次は 120 日後（`Prefs.reviewAskedMs`）。どちらも画面にフォーカスがあり（ほかの案内が出ていない）、車につながっておらず、高速道路を走っておらず、10km/h 未満のときだけ。Google Play 以外から入れたときは黙って何もしない。この作業環境では Google の Maven につながらないので、作業用の小さなビルドには代用品（stubs）を置き、実物の API は GitHub Actions のビルドで確かめる。
  - 入れなかったもの：Firebase（解析・クラッシュの収集。プライバシーの方針と合わない）・広告（AdMob・UMP）・課金。クラッシュは Play Console の Android Vitals で見る。
  - **Android Auto の審査（v2.21 で調べ直し）**：品質の決まりのうち、NF-1（自分で道案内）・NF-2（地図の面には地図だけ）・**SA-1（動く絵を出さない。運転中に使う分類すべて）**・**ST-1（文字を自動で流さない）**・PC-1 などに合わない。**スペアナを車の画面に出したまま製品版の審査を通す方法は無い**。審査が配布を止めるのはオープン テスト・製品版だけ（内部アプリ共有・内部テストは審査なし、クローズド テストは指摘のメールだけ）。利用者は**内部アプリ共有で使う**ことにした（v2.21）。詳しくは `docs/PLAY_CONSOLE.md` の 8 章。
  - **アプリ内アップデート・レビューは v2.21 から既定で止める**（`BuildConfig.PLAY_IN_APP`。Gradle の `-Papp.playInApp=true` で有効）。内部アプリ共有の版には働かず、内部テストの版（別の鍵）への更新を勧めるおそれがあるため。
- **内部アプリ共有（v2.21）**：AAB・APK のどちらを上げても Google Play ストアが入れるので、インストール元は Google Play。判定は `AutoDiagnostics.isFromPlay`（installer・initiator・update owner（Android 14 以降）のどれかが `com.android.vending`）。Google が内部アプリ共有用の鍵で署名し直すので、内部テスト・build-app の APK とは上書きし合えない（切り替えは「設定の引き継ぎ」で書き出し → 入れ直し → 読み込み。Shizuku の許可は入れ直しで消える）。開発者向け設定の「Android Auto の状態」に署名の証明書の SHA-256 を出す（起動時の `maybeShowOnce` は `collect(withSigner = false)` で軽く）。手順は README の「内部アプリ共有で入れる」。
- **版番号とクローズド テスト（v2.23.1）**：利用者の報告「v2.23.0 は内部のバージョン（版番号）が既存のものと重複していてアップロードできなかった」。build-app の版番号（`scripts/ci-app-env.sh` の `VERSION_CODE` = 2026-01-01 からの経過分）は v2.21 が 463041・v2.22 が 463265・v2.23.0 が 466258 で重なっていなかったので、同じファイルを 2 回上げた（リリースを破棄しても、上げたことのある版番号は使用済みのまま）か、同じ名前 `HighwayMode.aab` の前のファイルを選んだと考えられる。v2.23.1 から、できるファイルの名前に版と版番号を入れ（`OUT_NAME` = `HighwayMode-v<版>-<版番号>`。Artifacts の名前・build-hwdb のリリースのファイルも）、実行結果の Summary に上げ方を出し、設定の「このアプリについて」にも版番号を出す。同じ AAB を別のトラックで使うときは Play Console の「ライブラリから追加」。版番号の仕組みは変えていない（変えるなら、いままでより必ず大きくなるように）。
  - **審査の指摘「Auto アプリの品質に関するガイドライン: 許可されていないカテゴリ」**（2026-11 のクローズド テストの審査。「これらの問題を含むアプリ アップデートは承認されません」・期限「日付は未定」）：車の画面の機能が Android Auto で認められた種類に当たらない、という指摘。[Distribute to cars](https://developer.android.com/training/cars/distribute) ではクローズド テストは Non-blocking（知らされるだけで承認される）、オープン テスト・製品版は Blocking。クローズド テストでは配布を続けられる。製品版に出すなら車の画面を作り替える必要がある（`docs/PLAY_CONSOLE.md` の 8 章）。**審査を避ける方法は使わない・案内しない**。
- **内部アプリ共有の条件・クローズド テスト（v2.22）**：Play Console で「未公開のアプリ」（審査前）のままだと内部アプリ共有は「アプリを公開する必要があります」で使えない。セットアップを済ませてリリースを審査に送り、通ると使える。利用者はクローズド テストを始めた（クローズド テストの版は内部テストと同じアプリ署名鍵）。テスターが送れるよう、設定の「その他」に「不具合を報告する」（`SettingsDialogs.shareProblemReport`：`CrashLog.report`・`DualCarScreen.areaInfo`・版を見せてから、共有の画面で利用者が送り先を選ぶ。アプリは自分で送らない）。
- **起動を速くする（v2.21）**：`app/src/main/baseline-prof.txt`（このアプリの `com/example/**` と `androidx/car/app/**` 全体のワイルドカードの規則）と `androidx.profileinstaller`。AAB は Google Play がインストール時に、APK は初回起動後に端末が空いたとき（bg-dexopt）に前もって機械語にする。
- **不具合の記録（v2.21）**：`CrashLog`（`HighwayApp`（Application）で `install`）。落ちたとき（捕まえていない例外）に `files/crash_last.txt` へ書いてから Android に任せる。落ちずに済んだ失敗は `CrashLog.note`（最近 30 件。同じものは 10 秒に 1 回）で、車の画面の描画・テンプレート・タップ（`CarTemplates.safe`・`click`、`DualCarScreen`）から呼ぶ。開発者向け設定の「不具合の記録」で表示・コピー・削除。端末の外へは送らない・バックアップに入れない（`backup_rules` は含めるものだけを書いている）。
- **音声の番号を探す読み取り（v2.21）**：`SpectrumEngine.scanIfNeeded`（DUMP 権限・Shizuku で `dumpsys audio` を読む。出力が大きく重い）は、一時停止中は読まず、見つからない・鳴らないままなら 2→2→4→8→15→30 秒と間隔をあける（`SCAN_BACKOFF_MS`・`scanMisses`。再生開始・アプリの変更・新しい番号で戻す）。v2.20 までは 2 秒ごとに読み続けていた。
- **公開向けの文言（v2.19）**：利用者の指示「開発向けの文言・ポップアップを、公開しても違和感のないように」。起動時に一度出る Android Auto の案内（`AutoDiagnostics.maybeShowOnce`。Google Play 以外から入れていて Android Auto 17.7 以降のとき）は、利用者向けの短い案内（Google Play から入れ直す・その前に設定を書き出す）にした。調べた内容（インストール元・版など）を出す `AutoDiagnostics.show` は開発者向け設定から。通知へのアクセスの一覧に出る名前（`MediaListenerService` の label）はアプリの名前。スマホの縦画面のハイウェイ側の「方位 ±°」は出さない。地図データの版は日付で出す（`SettingsDialogs.formatVersion`）。**利用者の目に入る文言に、内部テスト・README・ビルド・確認用・版の経緯などを書かない**（確認用の表示は開発者向け設定へ）。
- **設定画面（v2.4、v2.5 で項目を追加）**：スマホの下部バーの［⋮］で `ui/SettingsActivity`（1 画面にまとめたもの。部品は `ui/SettingsUi`、ダイアログは `ui/SettingsDialogs`）。値は `data/Prefs` に保存し、選んだらすぐ反映（保存ボタンなし）。
  - v2.5 で、音声の読み取り（Shizuku。手順つき `SettingsDialogs.showShizukuGuide`）・渋滞情報（取得元・API キー・取り方の手順 `showKeyGuide`・キーの確認 `testKey`。おすすめは TomTom）・地図データの版（`mapVersion`）・Google マップのナビ連携を通常の設定画面に入れました。
  - 描画で毎回使う設定（到着予定の表示 `Formats.etaRemaining`、スペアナの色・高さ `SpectrumStyle`）は `data/AppSettings.apply` で変数に写します。設定を変えたら `AppSettings.changed` を呼ぶと `version` が増え、表示中の車の画面が 2 秒以内に読み直します（`DualCarScreen.reloadSettings`）。
  - **開発者向け設定**（`ui/DevSettingsActivity`）：公開版の設定画面に出さない項目（診断・デモ走行・ナビ連携の確認用の表示・地図データの細かい設定（配布元・Overpass・キャッシュなど）・Android Auto の状態）。音楽の画面の何もない場所を 20 回続けてタップ（`PlayerView.onSecretTap`）→ `DevAccess.prompt` でパスワード。コードには SHA-256 だけ（`DevAccess.PASSWORD_SHA256`。パスワードの文字はリポジトリ・README に書かない）。閉じたらロック。
  - 新しい開発者向けの項目は開発者向け設定へ、利用者向けの項目は設定画面のまとまりへ入れてください。
  - 行の右に小さな部品（色の見本など）を置くときは、`layoutParams` で大きさを決めてから渡す（`SettingsUi.makeRow` はその大きさで置く）。中身の無い `View` を大きさを決めずに置くと横幅いっぱいに広がり、題名の幅が 0 になって行が縦に長く伸びる（v2.13 までの「色」の行。利用者のスクリーンショット）。

## ビルドとテスト

- テスト：`./gradlew :core:test`（JVM のみ。v2.25.0 時点で 141 件すべて成功）。
- アプリ：`./gradlew :app:assembleRelease`（Android SDK が必要）。CI（`.github/workflows/build-app.yml`）は `:core:test :app:assembleRelease`（署名鍵があれば `:app:bundleRelease` も）を実行します。
- 地図データ：`.github/workflows/build-data.yml`（build-hwdb）が毎週作って `hwdb-latest` リリースに公開します。build-app はそれを同梱します。
  - **地図データの公開（v2.25）**：利用者の指示「作成は毎週今と同じタイミング。作成後に今のデータとの差分を確かめ、差分が無ければ更新・配布しない。差分があるときだけ更新・配布する。ほかに地図データの更新で直す・足すべきことがあれば足す」。いまの手順（`build-data.yml`）:
    - 作る（cron `17 18 * * 0` は変えていない。実際に始まるのは GitHub の混み具合で 4〜6 時間遅れることがあった）→ `datatool osm --meta osmTimestamp=<元データの時点>`（`osmium fileinfo -g header.option.osmosis_replication_timestamp`）→ 公開中の目録（`hwdb-latest/hwdb-manifest.json`）と、それが指す `japan-highways.hwdb` を取る（目録が 404 なら初めての公開。取れないときは比べられないので失敗にする）→ `datatool diff`（`--env` の `DIFF_IDENTICAL`・`DIFF_DROP`・`DIFF_SOURCE_OLDER` などで決める）。
    - 決まり: main 以外のブランチ・mode=check → 公開しない／mode=force → 公開／中身が同じ → 公開しない（成功）／元データの時点が公開中より古い → 公開しない（成功）／大きく減った（`HwdbDiff.MAX_DROP`：道路・出口分岐 2%、料金所・区域 3%、オービス・設備 10%、データのある区画 `MAX_TILE_DROP` 1%）→ 公開せず、定期実行・auto なら**実行を失敗**にして知らせる（`FAIL_BLOCKED`。確かめて問題なければ mode=force）。
    - 公開するとき: `datatool rebase`（中身が公開中と同じタイルは公開中のバイト列をそのまま使う）→ 公開中の版と最近 6 版（`PATCH_BASES`。リリースの一覧の `published_at` の新しい順）の `japan-highways.hwdb` を取って `datatool patch`（全体の 70% より大きい差分は作らない）→ `datatool manifest --patch … --changes-file <お知らせ>` → データ同梱の APK・AAB（公開するときだけ作る）→ リリース `hwdb-<YYYYMMDD>`（JST の日付。同じ日の 2 回目は `hwdb-<dataVersion>`。**前のリリースは消さない**: 差分ファイルの元に使う）を作ってから、目録を `hwdb-latest` に上げる（`--clobber`）。実行結果の Summary に判断・理由・お知らせ・差分ファイルの大きさ・変更の記録。公開しなかったが変わったとき・check のときは Artifacts `hwdb-check-<版>`。
    - 中身の比べ方（`core/hwdb/HwdbDiff`）: 道路（ウェイ ID）・出口分岐・料金所・オービス（ノード ID）・区域・設備（キー）ごとに、座標（1e-7 度）・タグ（アプリが使うものだけ、並べ替えて）から SHA-256 の先頭 8 バイトの指紋を作って比べる。タイルの指紋は要素の指紋を並べ替えたもの（`tileFingerprint`。不完全なタイルかどうかも入れる）。**`TileCodec` に新しい項目を足したら指紋にも入れる**（入れないと、その項目だけの変更を「同じ」とみなして公開しない）。お知らせ（`notice`）は、変わった地方（全部なら「全国」）・新しい IC/JCT/料金所・新しい SA/PA/道の駅・名前の変わったところ・消えたところ（各 3 か所まで）。同じ種類・同じ名前（空白は無視）の地点が反対側の版の `SAME_PLACE_M`（3km）以内にあるもの（`Named.redrawn`。OSM で描き直すと ID が変わり、同じ IC が追加と削除の両方になる）と、SA・PA・道の駅らしくない名前の区域（`isRestAreaName`。「新倉山菖蒲群生地」など）は出さない（記録には「※同じ名前の地点が近くにある（描き直し）」つきで出る）。
    - 差分ファイル（`core/hwdb/HwdbPatch`、`.hwdp`）: `HWDP` | 形式 1 | 前の版と SHA-256 | 新しい版と SHA-256・長さ | 新しい版のヘッダー | 変わったタイル（前の版と同じキーのタイルとバイト列が違うもの）。組み立て（`apply`）は新しい版のタイルの並びで、差分に無いタイルは前の版から（圧縮後の長さ・CRC・元の長さが合わなければ失敗）、最後に長さと SHA-256 を確かめる。失敗したら出力を消す。公開済みのデータで 3 日分 710 KB・3 週間分 2.2 MB（全体 7.1 MB）、組み立て 20ms。
    - 目録（`HwdbManifest`）に足した項目（古いアプリは読み飛ばす。`JsonReader.skipValue` で確かめた）: `osmTimestamp`・`changes`・ファイルごとの `patches`（`from`・`fromSha256`・`name`・`url`・`bytes`・`sha256`）。build-app は `files` だけを取る。
    - アプリ（`HwdbDownloader.download(m, cancel, bases)`）: 手元の全国の地図データ（`HwdbManager.openAll` の同梱・ダウンロード済み）のうち、`dataVersion` が差分の `from` と同じものから組み立てる（いちばん小さい差分）。差分の取得・組み立て・確かめのどこかで失敗したら全体を取る（`Result.patched`・`upToDate`・`downloadedBytes`）。`DataSyncService.doDownload` は、アプリ同梱のデータが同じか新しい版（または手元のどれかが目録より新しい版）なら何もせず「最新の地図データです」（ダウンロード済みの同じ版は、ダウンロードの中で SHA-256 を確かめ、合えば何もしない・壊れていれば取り直す）。起動時のお知らせ（`SettingsDialogs.updateMessage`）は量（差分なら「変わったところだけ」）と `changes`。
    - SA/PA のリレーションの組み立て（`OsmXmlLoader`）: リレーションの番号順・メンバーの並び順にした（v2.24 まではウェイ → リレーションの HashMap で、並びが表の大きさで変わり、1 本のウェイを 2 つのリレーションで使えなかった）。
    - 確かめ方: 作業用フォルダで、公開済みの 11/12・11/15・12/07 のデータの比較・書き直し・差分・組み立て（バイト単位で同じ）、build-data.yml の比べる〜目録を作る手順を手元で動かした（同じ中身 → 公開しない、3 週間前の中身 → 差分 6 つ、区画の 5% を消す → 止める）。作業用のブランチで build-hwdb を mode=check で動かし（2026-12-12）、元データの時点の読み取り・公開中の 12/07 版との比較（70 区画）・書き直し・差分 6 つ（12/07 から 1.5 MB）・目録までを確かめ、Artifacts の差分ファイルを手元の 11/12・11/16・12/07 の版に当てるとバイト単位で同じになった（Artifacts は `gh api repos/<owner>/<repo>/actions/artifacts/<id>/zip` で取れた）。テストは `HwdbUpdateTest`。
  - **build-app（v2.25）**：公開済みの地図データを取れないときは失敗にする（v2.24 までは警告だけで、地図データの無いアプリができた）。Summary に同梱した地図データの版。
  - **元データの取得（v2.23.1）**：2026-11-22・11-30 の定期実行が、Geofabrik（`download.geofabrik.de`）につながらずに失敗した（curl の exit 7。`--retry` は既定では接続の失敗を再試行しない）。いまは `--retry-all-errors`（6 回・60 秒おき）で再試行し、取れなければ予備の OpenStreetMap France（`download.openstreetmap.fr/extracts/asia/japan-latest.osm.pbf`。**この作業環境からは確かめられていない URL**）から取る。500MB より小さいファイルは使わない。まだ失敗するときは、実行の記録の「取得:」「取得元:」の行を見る。
- **IC の入口側（v2.17。`FacilityExtractor.resolveEntrances`）**：利用者の報告「バイパスで、IC の出口を過ぎて消えたあと、同じ IC の合流側（下道からの入口）をもう一度 IC として表示した」。原因は OSM の IC の名前の付いた分岐ノードが入口の合流点にもある（「○○IC」「○○IC入口」。`FacilityNameParser` は「入口」を外して同じ IC として読む）こと。IC・SIC の地点ごとに、60m（`Params.rampNearDist`）以内の頂点に本線から出るランプがあれば出口、合流するランプだけなら入口、どちらも無ければ名前の「出口」「入口」（`Parsed.entryWord`）で決め、入口・不明の地点は、同じ車線の前後 3km（`entrancePairDist`。`walkRoad`）に同じ IC の出口があれば消す（入口の地点は、不明の地点（出口の分岐ノードが分岐から離れて登録されたもの）も出口とみなす）。入口だけなら「出口なし」の写し（id + "e"）にする。エンジンでも、通過した IC（いちばん近い前方の IC が一覧から消え、その位置を走り過ぎた）と同じ種別・名前の IC を、同じ向き（90° 以内）で 3km（`REPASS_SUPPRESS_M`）走るまで出さない（`passedIcs`・`notePassedIc`）。テストは `IcEntranceTest`（直す前のコードでは「豊川IC→見附IC→豊川IC→…」と繰り返し出ることを確かめた）。
- **SA・PA・JCT の判定（v2.24。`FacilityExtractor`・`FacilityNameParser`）**：利用者の報告「IC はほぼ問題ないが、一般道の店舗が SA になる」「JCT の表示で IC がすべて同じ名前で埋まる」。判定は端末の中で地図データ（OSM の生データ）から行う（`GraphBuilder.build` → `FacilityExtractor.attach`）ので、地図データの作り直しは要らない。いまの決まり:
  - 区域（`highway=services` / `rest_area`）を名前で `AreaKind` に分ける（SAPA：○○SA・○○PA・ハイウェイオアシス／MICHI：道の駅／OTHER：そのほかの名前（トラックステーション・ドライブイン・駐車場・店）／UNNAMED）。SA・PA は ①その車線から分かれるランプが区域に入る ②区域が本線のすぐ左側 ③区域が本線にかかっている のどれかで、その向きの施設。道の駅・そのほかは、ランプがその区域で終わる（本線から直接入れる）ときと、バイパスのすぐ左側にあるときだけ（道の駅は `FacilityType.MICHINOEKI`、バッジ「道の駅」。`isRestArea` に入る）。名前の無い区域・SA の中の店などは、`aliasDist`（600m）以内の SA・PA の一部（設備はその SA・PA に入れる）で、別の施設にしない。
  - ランプと区域の関係は `touchLevel`（`TOUCH_ENTER`：区域の中で終わる・すぐそばで行き止まり／`TOUCH_PASS`：中を通り抜ける／`TOUCH_NEAR`：すぐそばを通る）で、いちばん強い関係の区域だけを使う（`rampAnchors`。ランプを戻りながら調べるとき、ほかの区域を通り抜けたらそこで止める `passesOtherArea`、U ターンの向きのランプ `uTurnRamp` は使わない）。片方の車線だけの区域（名前に「上り」「下り」・反対側に同じ名前の区域。`AreaInfo.neighbors`・`oneSided()`）は、対面通行の道路では左側の向きだけ（`wrongSideSpot`・`restSpots`）。
  - 出口の解析（`analyzeExit`）は、区域に入った（`touchedSapa`）と通り抜けた（`passedSapa`）を分ける。同じ本線へ戻るだけのランプ（SA・PA の出入口・並行する車線。`rejoinSearchDist` 4.5km まで本線をたどる）は JCT・出口にしない。推定出口（`addInferredExits`）も U ターンの向きは使わない。
  - 名前の無い分岐の名前（`fallbackName`）：近くの名称つき分岐から借りるのは**種類の合うものだけ**（IC は IC・スマート IC・種別の無い名前、JCT は JCT、SA・PA は SA・PA）で、距離は `borrowLimit`（同じ道路の反対車線 1.5km、同じ向き 1km、それ以外 400m。1.5km より遠いと隣の出口に同じ名前が付いた。升形IC）。v2.23 までは IC が近くの JCT の名前と種別をそのまま借りて、JCT の近くに同じ名前が並んだ。名前の手がかりの無い出口（v2.23 までの「出口」）は出さない。
  - 名前（`FacilityNameParser`）：まとめた名前（「浜松SA、スマートIC」「増穂IC・PA（上り）」「かつらぎ西PA/IC」「名和PA;道の駅大山 恵みの里」）は `parseParts` で分ける（出口を主にし、SA・PA は別の施設として並べる。id の末尾 `r`）。種別だけの部品（「スマートIC」）は前の名前を使う（`bareType`）。「○○スマート」は SIC（v2.23 までは「スマート」という名前の IC と読んでいた）。`restKey`（「ヶ」「ケ」・「之」「の」・空白をそろえる）で同じ休憩施設を見分け、`RouteAhead.addFacility` は 3km 以内の同じ `restKey` の SA・PA・道の駅を 1 つにする（SA と PA の違いも同じとみなす）。
  - 確かめ方：作業用フォルダで全国の地図データの全区域・全分岐を判定して一覧にし、直す前と比べた（SA・PA 1,964 件。直ったもの: 升形IC の名前の取り違え・反対車線の増穂PA・占冠・和田山・朝来・西山・山形PA の重複など。「浜松スマートIC と浜松SA」のような、まとめた名前を分けた組は意図どおり）。テストは `RestAreaJudgeTest`（合成した道路網。本線の脇の道の駅・ドライブイン、名前の無い区域、反対車線の SA の区域を通り抜けるスマート IC のランプ、片方の車線にだけ分岐ノードのある JCT、対面通行の道路の SA）。
- **主要バイパスの判定（v2.15 で作り直し。`core/graph/BypassClassifier`）**：利用者の報告「バイパスでない一般道が、5km 先のバイパスの IC の延長として対象になった」（国道 23 号の名四国道）。いまの決まり：①信号・横断歩道・踏切のノード（`OsmDataSet.barrierNodes`。データ作成ツールの `OsmXmlLoader`・Overpass の取得の両方で読む）と、国道どうしの平面交差を「区切り」にする（反対車線にも写し、ウェイの途中なら分ける `prepare`）、②IC の間（10km 以内）・前後 1.5km を候補にする（区切りはまたがない）、③区切り無しでつながったひと続きの区間に、出口の IC が 2 か所以上・長さ 3km 以上のときだけ採用、④自動車専用・有料の区間どうしの間（道のりが両端の距離の 1.3 倍＋300m 以内。峠の旧道を除くため）と、そこから続く IC のある区間は採用。
  - 判定を変えたら、**確認用のワークフロー check-bypass**（`.github/workflows/check-bypass.yml`。`claude/**` のブランチで判定・datatool を変えて push すると自動で動く。全国のデータで判定して一覧を出すだけで、公開はしない）の結果を見る。一覧は記録（ログ）の最後に、名前ごとにまとめて出る（`BypassClassifier.summary`）。この作業環境からは記録のファイルを直接取れない（保存先のホストが許可されていない）ので、GitHub の MCP の `get_job_logs`（`return_content: true`・`tail_lines` は 170 くらい）で読む。細かい一覧は Artifacts の `bypass-report`。
  - v2.15 の確認結果（2026-11-12 の全国データ）：信号・横断歩道・踏切は約 10.3 万か所、採用 93 区間・921km（上下線を別々に数えた合計）。名四国道は対象外、名豊道路（151km・IC 36）・衣浦豊田道路・静清バイパス・新潟の各バイパスなどは採用。IC が 1 か所以下しか登録されていないバイパス（松永道路・豊田南バイパスなど）は対象外（表示する IC が無いので、そのままにしている）。
- **`:app` は実機・CI でしか確認できていません**。これまでの作業環境では Android SDK を使った完全なビルドができず、描画は AWT の代替実装で `PlayerRenderer` / `PanelRenderer` を PC 上で描いてプレビュー画像（`docs/preview_*.png`）を作っていました（そのプレビュー用の道具はリポジトリに入っていません）。
- 変更後は少なくとも `:core:test` を通し、`:app` は Kotlin のコンパイルが通ることを確認してください。
  - v2.4 の作業環境では dl.google.com（Android SDK・Google Maven）につながらず、ルートの `build.gradle.kts` が AGP を読むため `./gradlew :core:test` もそのままでは動きませんでした。作業用フォルダ（リポジトリの外）に Gradle の小さなビルドを作り、`:core` はリポジトリのソースを指してテスト、`:app` は Maven Central の `org.robolectric:android-all:16-robolectric-13921718`（Android 16 のフレームワーク）と、androidx（Car App Library 1.7.0・lifecycle・core）・Shizuku・`R`・`BuildConfig` の代用品（使っている部分だけの Java のスタブ）で Kotlin をコンパイルして確認しました（この道具もリポジトリには入れていません）。
  - リポジトリの `.github/workflows/`（build-app・build-hwdb）は v2.4 の直前のコミットで消えていたので、v2.3 の内容のまま戻しました。
  - v2.5 も同じ方法（作業用フォルダの小さな Gradle のビルド）で `:core:test` と `:app` の Kotlin のコンパイルを確認しました。
  - v2.6 では見た目の確認に、作業用フォルダで **Skia（Android と同じ描画エンジン）の JVM 版 Skiko**（Maven Central の `org.jetbrains.skiko:skiko-awt` と `skiko-awt-runtime-linux-x64`）の上に、`android.graphics`（Canvas・Paint・Bitmap・Shader・Path など）の代わりを書き、リポジトリの `PlayerRenderer.kt`・`SpectrumPainter.kt`・`SpectrumStyle.kt`・`ArtPalette.kt`・`Guidance.kt` をそのままコンパイルして PNG に描きました（`NowPlaying`・`SpectrumEngine` は代用品）。README の `docs/preview_v26_*.png` はこれで作ったものです（道具はリポジトリに入れていません）。Robolectric は依存の androidx.test が Google のサーバーにしか無く、この環境では使えませんでした。

## 守ること（重要）

- **API キー（渋滞情報の HERE / TomTom / Google など）をリポジトリに入れない**。キーは利用者が端末の設定画面（v2.5 から通常の設定の「渋滞情報（リアルタイム）」。v2.4 は開発者向け設定）で入力し、端末内にだけ保存します。
- **署名鍵 `upload.jks` とそのパスワードをリポジトリに入れない**。GitHub の Secrets（`UPLOAD_KEYSTORE_BASE64`, `UPLOAD_KEYSTORE_PASSWORD`, `UPLOAD_KEY_ALIAS`, `UPLOAD_KEY_PASSWORD`）にだけ置きます。`.gitignore` の `*.jks` / `*.keystore` の除外を外さないでください。
- **Android Auto のアプリ検証を回避する方法は使わない・案内しない**。車の画面に出す方法は、Google Play Console の内部アプリ共有（v2.21 から利用者が使う方法）・内部テストと、PC の Desktop Head Unit（DHU）だけにします。
- **コミット・プッシュ・main へのマージは利用者の指示に従います**（いまの指示: 作業が終わったら、別の指示が無い限り main へのマージと build-app の実行まで行う）。
- 改行コードは `.gitattributes` で LF に統一しています（`*.bat` / `*.cmd` だけ CRLF）。
- 新しい権限を追加したり、取得するデータを変えたりしたら、`docs/PRIVACY.md` も更新してください。

## 実機で未確認の点（v2.25.0 時点）

利用者の実機での確認待ちです。報告があればここから調べてください。

v2.25 で入れたもの:

- build-hwdb: v2.25 にしてから最初の定期実行（2026-12-14 月曜）が、公開中の 12/07 版と比べて公開するか（OpenStreetMap は毎週変わるので、たぶん公開になる）。差分ファイル（最大 6 つ）・目録の `changes`・リリースの説明・Summary の見え方。`osmium fileinfo -g header.option.osmosis_replication_timestamp` で元データの時点が取れるか（取れないと警告になり、古い元データの止めが働かない）。変更が無い週に「公開しません（変更なし）」で成功するか。
- アプリ: 起動時の「新しい地図データがあります」に「変わったところだけ ○ MB」と主な変更が出るか。更新で差分から組み立てられるか（通知の「変わったところをダウンロード中」、終わったら「更新しました（… 作成・変わったところだけ ○ MB）」）。手元の版が古すぎて差分が無いとき・差分が合わないときに全体をダウンロードするか。最新のときに「最新の地図データです」と出るか。
- build-app が、地図データを取れないときに失敗になるか（ふだんは成功し、Summary に同梱した地図データの版が出るか）。

v2.24 で入れたもの:

- ナビの帯: Android Auto で Google マップが案内中、曲がったあとの長い直進で、高速道路では「○○IC まで道なり」と距離（ハイウェイの一覧と同じ）、一般道では「道なりに進む・到着予定」が出るか。Google マップが次の案内（曲がる場所・分岐・出口）の通知を出したときに替わるか（曲がる場所が近づいても通知が来ないなら、道なりの表示のまま曲がる場所を過ぎてしまう。そのときは「最近受け取ったナビの通知（30 件）」のコピーをもらう）。目的地に着いたら消えるか。
- GPS と推測航法: 開けた場所で 1 秒ごとの入れ替わりが無くなったか。トンネルに入ったら約 3〜6 秒で推測航法になり、出たらすぐ GPS に戻るか（測位の間隔による）。車速信号がある車で速度の出どころが「車速信号」のまま安定するか。車の GPS を使っているときの「車の GPS ±」の表示。「位置と速度（確認用）」の内容（測位の届く間隔・遅れ。端末ごとに違う）。電池の減り方が変わっていないか。
- SA・PA・JCT: 一般道の店・駐車場・道の駅が SA・PA として出なくなったか（本線から直接入れる道の駅・バイパス沿いの道の駅は「道の駅」で出る）。JCT の近くの IC に JCT の名前が並ばなくなったか。いつも通る SA・PA・IC・JCT が消えていないか（名前の無い分岐の名前を借りる距離を短くしたので、名前の手がかりの無い出口は出なくなった）。まとめた名前（「○○SA・スマートIC」など）の SA・PA とスマート IC が別々に出るか。

v2.23.2 で入れたもの:

- Android Auto で Google マップが案内しているとき、このアプリに切り替えても帯が出続けるか（距離が減っていくか、案内地点を過ぎたら「案内中・到着予定」になるか、次の案内で替わるか）。案内を終えたとき・到着したとき・車から外したときに帯が消えるか（消えないときは「最近受け取ったナビの通知（30 件）」のコピーをもらう）。
- Yahoo!カーナビで案内中に「目的地 ○○」の帯が出るか。Android Auto で Yahoo!カーナビ・moviLink を案内させたまま、このアプリに切り替えたときに案内の通知が出るか（記録の 30 件で確かめる）。

v2.23.1 で入れたもの:

- クローズド テストに `HighwayMode-v2.23.1-<版番号>.aab` を上げられるか（版番号の重複が出ないか）。設定の「このアプリについて」の版番号が Play Console のバージョン コードと同じか。
- 次の定期実行の build-hwdb（毎週月曜 3:17）が成功するか（Geofabrik につながるか、予備の OpenStreetMap France から取れるか）。
- 最初の説明（使う情報と権限）の新しい文。権限が足りない人にだけもう一度出るか。

v2.23 で入れたもの:

- TomTom の道路の流れ：渋滞の手前から（案内板と同じくらい前から）一覧・帯・状態の表示に出るか。流れのタイルが読めるか（「渋滞情報（確認用）」の「道路の流れ（タイル）」の枚数・値の範囲。値が 0〜1 でなければ属性の意味が想定と違う）。混雑（橙）が多すぎないか・渋滞でない所に出ないか（反対車線・並行する一般道・高架の下の道路）。タイルの無料枠（月何枚か）と通信量。
- 照合の許容を 25m にしたことで、反対車線・分岐の先の渋滞が自分の車線に載らないか。
- JCT で別の路線に入ったとき、約 1 分で新しい路線の渋滞が出るか。
- 「キーを確かめる」で「ただし…取得できません」が出ないか（キーで流れのタイルが使えるか）。
- Android Auto の画面の Google マップで案内しているとき、帯・ハイウェイの一覧の照合が働くか（「最近受け取ったナビの通知（15 件）」で、どの通知に案内が入っているか）。ほかのナビのアプリ（Yahoo!カーナビなど）を Android Auto で使ったとき。お知らせ・宣伝の通知を案内と取り違えないか。案内の通知が消えてから 6 秒残る帯が気にならないか。

v2.22 で入れたもの:

- 設定の「不具合を報告する」：内容が表示され、「送る」でメールなどの共有の画面が開くか。

v2.21 で入れたもの:

- 内部アプリ共有（AAB・APK）で入れたときに「Android Auto で使うには（Google Play 以外から…）」が出ないか。開発者向け設定の「Android Auto の状態」のインストール元・署名の証明書。Android Auto の一覧に出るか。
- 車の画面のカクつき：起動直後・大きい画面で減ったか（「車の画面の表示範囲（確認用）」の描画の様子: fps・遅れ・描く時間）。ハイウェイ側の画面が約 1 秒ごとに更新されるか（別のスレッドでの描き直し。ずれ・ちらつき・古い内容が出ないか）、施設を押したときの反応。下部のバーの表示（曲名の流し表示・到着予定の時刻・渋滞の要約）が更新されるか。
- 画面の切り替え：ボタンですぐ切り替わるか（フェードなし）、自動の切替の短いフェード。ハイウェイだけ → 音楽に戻したときにスペアナがすぐ動くか。アナログメーターの目盛り板（描画の記録にした。見た目が前と同じか）。
- 60fps（試験）にしたとき、なめらかになるか・重くならないか（車・スマホによる）。
- ベースライン プロファイル：AAB で入れたとき、起動直後のカクつきが減ったか（APK は次の日以降）。
- 一時停止中・番号が見つからない音楽アプリで、Shizuku の読み取りが続かないか（スペアナの診断画面の読み取りの状態）。
- 不具合の記録：落ちたときに記録が残るか（開発者向け設定）。

v2.20 で入れたもの:

- リソースの縮小（`isShrinkResources`）で、画面・アイコン・車の画面のボタン・通知のアイコンが欠けていないか（使っている画像が消されていないか）。
- 最初の説明（使う情報と権限）が、新しく入れたとき・権限が足りないときに出て、「同意して続ける」で権限の確認が出るか。前の版から更新した人（権限がそろっている）には出ないか。
- 設定の「プライバシーポリシー」でページが開くか。
- アプリ内アップデート（Google Play で新しい版を出して 2 日後。内部テストでも動く）・アプリ内レビュー（条件を満たしたとき 1 回）。運転中・車につないでいる間に出ないか。

v2.19 で入れたもの:

- 設定の書き出し・読み込み：保存先を選ぶ画面（Google ドライブ・ダウンロードなど）で書き出せるか、読み込みで設定・スペアナ・API キー・オービスが戻るか（読み込んだあと設定画面が開き直り、車の画面にも反映されるか）。Play ストアの版 ⇔ APK の切り替え（アンインストール → 入れ直し → 読み込み）。
- 自動バックアップ：入れ直したときに設定が戻るか（端末のバックアップがオンで、バックアップが作られたあと。すぐには作られない）。
- Shizuku：更新のあと「音声の読み取り」が許可済みのままか、外れていたら自動で取り直すか（Shizuku が動いているとき）。取り直せないときの案内が 1 回だけ出るか。
- 開発向けの文言を直した画面（Android Auto の案内・通知へのアクセスの一覧の名前・地図データの更新のお知らせ）の見え方。

v2.18 で入れたもの:

- 2 画面で、下のバーがハイウェイ側に収まり、音楽側が一番下まで出るか（車・スマホの横画面）。利用者の車で音楽側が縦長の並び（上に 3 行・中央にジャケット）に変わった見え方、案内中の並び（`splitWideGuide`。帯 2 行）。バーのボタン（幅 約 120px）の押しやすさ。
- 右上のボタン: 画面に触れたあと 1 つ（アイコンだけ）になるか。高速道路でオービス登録・外でスペアナの表示が出るか。アイコンだけのボタンの大きさ（見積もり 72dp）で施設一覧のずらし方が合っているか。`onClick` が届かない車（タッチできない車）では今までどおりのボタンのままか（確かめられる車が無い）。
- 車のメニューの 1 行目「前方の施設の一覧」から施設の一覧・詳細が開くか（画面の段の数の決まりに触れないか）。

v2.17.1 で入れたもの:

- 2 画面で案内中の 3 行の文字（スマホの横画面: 左下に 3 行・右下に操作ボタン。車: 上に 3 行）の見やすさ、右下に移った操作ボタンの押しやすさ、スペアナの高さ。距離の読めない案内（「東に進む」など）を大きく出した帯。

v2.17 で入れたもの:

- Car App Library 1.8.0-rc01 で、左上の「アップデートを確認」が消えて、右上（左上）のボタンが出るようになったか（推測による対策。出なければ「車の画面の表示範囲（確認用）」の Car App API レベルと、Android Auto の版をもらう）。1.8.0-rc01 にしたことで、ほかの画面（メニュー・スペアナの表示・施設一覧・動作状態）が変わっていないか。
- 車の画面の下のバー（いつも表示）と［≡］メニューが押せるか（画面のタッチ `onClick` が届くか）。高速道路の外でバーを出したことで、音楽の画面が狭く見えないか。
- 2 画面のスペアナをジャケットに重ねた見え方（ジャケットの色によって見にくくないか）、案内の帯の大きさ・2 行の案内の文、車の画面の 30fps での重さ。
- バイパスの IC が 2 回出なくなったか。いつも通る IC が消えていないか（入口側だけに名前のある IC を入口とみなして消しすぎていないか）。

v2.16 で入れたもの:

- スペアナの高さ：実際の曲で上に張り付かなくなったか（平均 4〜5 割・天井はとても強い拍だけ）。低すぎ・動きが小さすぎにならないか。全体の高さの自動合わせ（約 4 秒）が、曲の変わり目・静かな部分から盛り上がる部分への切り替わりで不自然に見えないか。
- 曲の音量：静かな前奏・A メロが低く、サビで元の高さになるか（A メロが長く続いても低いまま）。`getMeasurementPeakRms` の最大値（mPeak）が端末で読めるか（診断画面の「音量の読み取り」）。スマホの音量を変えたとき、Android Auto の音声の経路、もともと静かな曲（クラシックなど。慣れるまで 1〜2 分低め）。
- ナビの帯：Android Auto につないだだけ（運転モード）では出ないか。Google マップで案内を始めると出るか・終わると消えるか（約 6 秒）。Android Auto でナビ中に、スマホの Google マップの通知が案内の形になるか（運転モードの通知のままだと帯は出ない）。
- ほかのナビアプリ（Yahoo!カーナビ・moviLink・カーナビタイム・COCCHi など）：案内中に通知に距離・曲がる方向を出すか、帯が出るか（出なければ「ナビアプリの連携（確認用）」のコピーをもらう）。

v2.15 で入れたもの:

- スペアナの新しい解析：実際の曲で、低音が左・歌が中ほど・ハイハットが右に出るか。大きさ・動きが v2.14 と同じくらいか。**波形がつながるか**（診断画面の「波形の読み取り」：履歴が 8192 まで伸びるか、つなぎ直しが増え続けないか。端末・Android の版・Android Auto の音声の経路で違う可能性）。つながらない端末では低音の帯が隣どうし似た動きになる（細かさが約 47Hz になる）。解析の重さ（80 回/秒）。「そろって下がったら戻す」が、曲によって不自然に見えないか。
- 車の画面のカクつき：出す時刻をそろえた効果（スマホの画面が消えているとき・点いているとき）。ハイウェイ側の表示が 1 フレーム遅れて更新されることによる違和感が無いか。
- 車のメニュー：照明の色が押すたびに切り替わるか（落ちないか）。施設一覧・SA/PA の切り替え（いったん最初の画面に戻ってから開き直す動き）・動作状態・メニューのスイッチ。ほかに落ちる画面が無いか。
- 下のバーの曲名が流れるか（車の画面・スマホの横画面）。
- 切断後：3 分後に通知が消えて止まるか（スマホが眠っていても）。つなぎ直したら続くか。高速道路を走行中に切れたとき止まらないか。車のメニューの電源のボタンですぐ止まるか。スマホで開いているときは止まらないか。
- バイパス：名四国道など一般道が対象外になったか。いつも使うバイパスが対象のままか（対象外になったものがあれば、場所を聞いて check-bypass の一覧と照らす）。
- 「ジャケットの色」のとき、再生ボタン・再生位置のバーがスペアナと同じ色か（白黒のジャケットでは銀色）。

v2.14 で入れたもの:

- 設定画面の「色」の行が 1 行に戻ったか（見本の四角の大きさ）。メーターを選んだときだけ「メーターの照明の色」「メーターの数」「ピークのランプ」が出るか。
- 再生位置のバーを指で動かしたときに、つまみ・吹き出しが指に追従するか。離したあと前の位置に戻って見えないか（音楽アプリによって、新しい位置の知らせ方が違う）。スマホの画面の端からの戻る操作（ジェスチャー）と重ならないか。
- 車の［メニュー］→「スペアナの表示」：見本の絵が出るか（大きさ・荷の重さ）、走行中も 2 段で選べるか、選ぶと音楽の画面に戻って切り替わるか、「メーターを 1 つにする」のスイッチ、照明の色の一覧、右上の電源のボタン（終了）。
- 新しいアナログメーターの見た目（照明の色ごと、車の画面の 30fps での重さ、PEAK のランプ、1 つにしたとき）。新しい名前が分かりやすいか。

v2.13 で入れたもの:

- LED（標準）が実際の曲で上に張り付かないか（特に右端の高音）、左右の端の数本が同じ高さで動かないか。高さ・動きの速さが v2.12 と同じくらいか（強い拍だけ一瞬天井に届く）。音の無い音域の帯が消えて見えるのが不自然でないか（高音の無い曲の右端など）。
- カーオーディオ（ブルー）の白いピークの動き（少し浮いて加速して落ちる）が自然か。カーオーディオ 3 種の高さが v2.12 と同じくらいか（2 乗 × 1.2）。
- 帯を 48 にしたことによる重さ（解析は軽い。描く本数は変わらない）。

v2.12 で入れたもの:

- 横画面の LED が縦画面と同じ細かいブロックに見えるか（本数が増える）。動きの速さ（上がり 0.012 秒・下がり 4.0/秒）、横画面で上に張り付かないか（伸び 1.0・天井はとても強い拍だけ）。

v2.11 で入れたもの:

- 一時停止してしばらくたってから再生ボタンで再生できるか（効かなければ音楽アプリの名前と、開発者向け設定の診断のセッションの一覧をもらう）。
- LED のブロックの形（横画面）、カーオーディオの高さ（1.5 乗）、ブルーのピークが落ちるか、右端（高音）が張り付かないか、横画面の余白（幅の 4.5%）。

v2.10 で入れたもの:

- 実際の曲で、バーが俊敏に動き、張り付かずにメリハリが出るか（上の「動きと高さ（v2.10）」の数字で調整する）。カーオーディオ 3 種・針のメーターの動き。
- 横に長い車の画面・スマホの横画面で、端まで使った配置の見え方（ボタン・シークの位置）。

v2.9 で入れたもの:

- 実際の曲で、動きが設定画面の見本のようになめらかに見えるか（遅すぎ・拍に遅れるなら `RISE_W`・`SMOOTH_ATTACK` を上げる。まだちらつくなら `SMOOTH_RELEASE`・`FALL_W` を下げる）。バーの高さが変わっていないか（ならしで少し高めになる）。
- 再生していないときに何も出ないか。カーオーディオのブルー（約 30 段）・ステレオ（9 本・二重線）の見え方。メーターがいつも 2 つ出るか。

v2.8 で入れたもの:

- 枠・表示窓・消えている段をなくした見た目（LED 以外の 9 種類）と色（背景は LED と同じ、ピークは白っぽい色、ブルー照明の針は白）が見やすいか。
- 針のメーターが実際の音楽で端に張り付かず、拍に合わせて振れるか（入力の作り方は試しの曲で調整しただけ。振れすぎ・振れなさすぎなら `EXPAND`・`CENTER_VU`・`AVG_TAU` を直す）。縦長の区画で 1 つの大きなメーターになる配置。

v2.7 で入れたもの:

- カーオーディオ 3 種（ブルー・ステレオ・イコライザー）が動画に近いか（本数・色・動き・ピークの動き）。実際の音楽での振れ方（入力を 1.1〜1.2 倍にしている）。射影変換で描く台形の重さ（車の画面の 30fps）。
- 動画の確認には、作業環境のネットワーク設定で `x.com`・`cdn.syndication.twimg.com`・`video.twimg.com`・`pbs.twimg.com` を許可してもらった（埋め込み用の情報 `cdn.syndication.twimg.com/tweet-result?id=…` から動画の URL を取り、ffmpeg でコマにして測った）。

v2.6.1 で入れたもの:

- 右上のボタンが出たとき、一覧がボタンの下まで下がるか（見積もり 80dp で足りるか。足りなければ「車の画面の表示範囲（確認用）」の値をもらう）。

v2.6 で入れたもの:

- カーオーディオ表示・表示窓・照明付きメーターの見た目と重さ（車の画面の 30fps。斜めのバーは ANTI_ALIAS で描くので少し重くなる）。写真の雰囲気に近いか（紫の強さ・段の細かさ・バーの明るさ）。
- 針の速さ（約 0.07 秒）が速すぎないか・ちらつかないか。
- 縦画面・車の 2 画面でジャケットが小さくなりすぎないか（区画の高さの約 56%）。
- 音楽の画面の案内の帯: Google マップの通知の大きなアイコンが矢印の画像か（開発者向け設定の確認用の「矢印の画像: 読み取れた」）、一般道の案内の言い回しでの矢印の推定、距離の表示、帯のタップで Google マップが開くか。Android Auto 接続中もスマホに通知が出て帯が出るか。

v2.5 で入れたもの:

- Google マップのナビの通知の実際の形（題名・本文・独自の表示の部品の名前）と、照合が合うか（JCT の乗り換え先・降りる IC）。日本語の案内の言い回し、距離の書き方（「500 m」「1.2 km」など）。合わないときは開発者向け設定の「Google マップのナビ連携（確認用）」のコピーをもらって直す。
- Android Auto に接続中も Google マップがスマホに案内の通知を出すか、車の画面でこのアプリを表示している間も読み取れるか。
- スペアナの新しい表示（特にレトロ・アナログメーター）の見た目と重さ（車の画面の 30fps）。ジャケットの色が期待どおりか（暗い・淡い・白黒のジャケット）。カラーコードの入力。
- スペアナの長押しでの切り替え（ジャケットのタップ・20 回タップと干渉しないか）。
- 設定画面の新しい項目（Shizuku の手順の分かりやすさ、TomTom のキーの確認、地図データの版の表示）。

v2.4 で入れたもの:

- 右上のボタンが隠れたら一覧が戻るか（最後の操作から約 10 秒。ダイヤル操作でボタンを選んでいる間は、ボタンが出たまま一覧だけ戻って重なる可能性がある）。`onClick` が「ボタンを出すためのタップ」でも届くか（届かない車では、ボタンが出ても一覧がずれない）。
- 設定画面・開発者向け設定の見た目（縦・横画面、文字の大きさ）、パスワードの入力（キーボードがすぐ出るか）、権限の行の表示。
- 音声案内のテスト再生・音量・話す速さ（端末の音声合成による違い）。スペアナの色（特に「ジャケットの色」を車の画面で）。
- 到着予定の「残り時間」表示（ハイウェイの一覧・下のバー・車の施設一覧・通知）、画面の向きの固定、「高速道路を走行中だけ画面を消さない」、電池の節約のオフ、音楽に戻るまでの時間。

v2.3 までのもの:

- 画面切替時にスペアナが止まる問題の修正（付け直し・世代管理・dumpsys の別スレッド化）と、カクつきの改善。
- Amazon Music の音声の自動探索（`SessionProber`）で、実際に見つかるか、見つかるまでの時間。
- 右上のボタンが出ている間だけ一覧をずらす動き（`onVisibleAreaChanged` の通知のしかたは車種・Android Auto の版で違う可能性がある）。
- ハイウェイだけの表示（横長画面の 2 列）・到着予定時刻を大きくした表示の見やすさ。
- 電池の節約（GPS の間隔の切替）で、高速道路に入ったときにすぐ毎秒に戻るか。
- 文字がにじむ件は、Android Auto の開発者向け設定の「動画の解像度」（720p / 1080p）でも改善する可能性がある（README の「文字をくっきりさせる」）。

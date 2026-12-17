# mmocreative ワイヤープロトコル (MOD ⇔ プラグイン)

MC 1.21.8 / protocol 772。**クライアント MOD (Fabric) とサーバープラグイン (Paper) が
必ずこの仕様で一致すること。** 変えたら両方直す。

## チャンネル (custom payload / plugin messaging)

名前空間はすべて `mmocreative`。

| ID | 向き | 用途 |
|---|---|---|
| `mmocreative:hello`    | C→S | MOD 在席通知。接続直後に 1 回。ペイロード = protocol バージョン (VarInt=1) |
| `mmocreative:catalog`  | S→C | アイテムカタログ。hello を受けたら送る。分割送信あり (下記) |
| `mmocreative:refresh`  | C→S | 手動再取得要求 (キー割り当て or コマンド)。ペイロードなし |

Fabric 側は CustomPayload、Paper 側は `Messenger` の `mmocreative:xxx`。
**Paper のチャンネル名は小文字コロン必須** (`mmocreative:catalog`)。

## カタログのエンコード (`mmocreative:catalog`)

RegistryFriendlyByteBuf ではなく **素の FriendlyByteBuf の手書き** で相互運用する
(Paper/NMS の ItemStack ストリームコーデックに依存しない。バージョン差で壊れるため)。

```
VarInt   schema        = 2
VarInt   chunkIndex               // 分割の何枚目か (0 始まり)
VarInt   chunkCount               // 総枚数。クライアントは全部揃うまでタブを作らない
VarInt   entryCount    (このチャンク内の件数)
repeat entryCount:
  String  type         // MMOItems の Type 名 (例 "SWORD")。ID の一部
  String  id           // テンプレート ID (例 "CUTLASS")
  String  material     // 表示アイコンのバニラ item id (例 "minecraft:diamond_sword")
  String  displayName  // JSON テキスト or 平文。クライアントはそのまま Text 化
  VarInt  flags        // bit0=custom_model_data あり, bit1=item_model あり
  [VarInt customModelData]  // flags bit0 のときだけ
  [String itemModel]        // flags bit1 のとき。名前空間 id (例 "mmoitems:cutlass")
  VarInt  loreCount
  repeat loreCount: String loreLine   // 表示用ロア (JSON テキスト or 平文。見た目だけ)
  String  typeName     // schema 2: Type の表示名 (例 "Sword")。種別タブのタイトル
  String  typeIcon     // schema 2: Type のアイコン素材 id (例 "minecraft:iron_sword")
```

- **MMOItems 以外の相乗りがある。** SRPG の呪文スクロールを種別 `SRPG_SCROLL`
  (タブ名「スクロール」) として**全種別の後ろ**に足す。中身は MMOItems のテンプレートではなく
  プラグインが組み立てたアイテムだが、**送る形は同じ**なので MOD 側の扱いは変わらない。
  取り出しのときだけサーバーが `Type.get()` を通さずに作り直す
- エントリは **種別 → Tier (item-tiers.yml の記述順、低い方が先) → ID** の順に並べて送る。
  クライアントは並び替えず、type ごとに区切って種別タブを作る (出現順)
- **表示はアイコン素材 + 名前 + model/lore だけ。** 属性値などの本体 NBT は送らない。
  本物は取り出し時にサーバーが作る (下記) ので、タブは「見て選べる」だけでよい
- 文字列は UTF-8。ByteBuf の String は既定で長さ上限があるので、
  長いロアは切る (表示専用)

## 取り出し (creative pull) の扱い

クライアント側:
- タブのアイコン ItemStack に **custom_data コンポーネント** で
  `{mmocreative:{type:"SWORD", id:"CUTLASS"}}` を埋める (バニラ側で保持される)
- プレイヤーがクリエイティブでスロットへ置くと、バニラは
  `ServerboundSetCreativeModeSlotPacket` でその ItemStack を送る (マーカー込み)

サーバー側 (`InventoryCreativeEvent`):
- 置かれた ItemStack の custom_data に `mmocreative` があれば、
  **type/id を読み、MMOItems.plugin.getMMOItem(Type.get(type), id) から新品を生成**して
  イベントの `setCursor` で差し替える (クライアント由来の NBT は捨てる = 偽造防止)
- マーカーが無ければ何もしない (通常のクリエイティブ操作)

これにより、固有 ID・RNG ステータスが毎回正しく振られ、config 変更も即反映される。

## MOD 在席の検出

Paper は `PlayerRegisterChannelEvent` で `mmocreative:catalog` の登録を検知できる。
登録が来たプレイヤーにだけ hello 応答を待って catalog を送る
(バニラ/統合版クライアントには一切送らない)。

## スキルキー (`mcrpg:keys`) — 別プラグインの口

**これは MMOCreativeBridge ではなく SRPG プラグイン (`/opt/mcrpg`) の仕様。**
MOD が相乗りしているだけなので、**正はあちらの
`java/mcrpg-plugin/src/main/java/dev/shiba/mcrpg/bind/ModChannel.java` の Javadoc**。
食い違ったらそちらが正しい。ここには MOD 側の実装メモだけ置く。

| ID | 向き | 用途 |
|---|---|---|
| `mcrpg:keys` | C→S / S→C | スキルキー。**1 チャンネルを双方向に使う**（先頭 1 バイトが種別） |

```
C→S  0x00 HELLO    int protocol(=3), UTF modVersion    入室時に 1 回。これが来るまでキーは通らない
     0x01 KEY      UTF keyName                         "MOD_1".."MOD_12"。押下ごとに 1 通
     0x02 RESYNC   -                                   割り当ての再送要求
     0x03 SELECT   UTF spellId                         [p2] ホイールを離した先
     0x04 ACCESSORY_CLICK int index, int button        [p3] アクセサリー枠を押した
S→C  0x00 WELCOME  int protocol, int modKeys, boolean enabled
     0x01 SYNC     int count, count 回 { UTF key, UTF skill, double cooldownSeconds }
     0x02 COOLDOWN UTF skill, double remainingSeconds
     0x03 WHEEL    UTF wheelId, int count, int selectedIndex,   [p2]
                   count 回 { UTF spellId, UTF display, UTF iconMaterial,
                              int argb, double castSeconds,
                              double cooldownSeconds, double mana }
     0x04 SELECTED UTF spellId                         [p2] サーバー発の選択変更
     0x05 ACCESSORY int slots, int usable, int count,  [p3] アクセサリー枠の中身
                   count 回 { int index, UTF material, int customModelData,
                              UTF display, int amount, boolean active }
     0x06 STATS    int count,                        [p4] 自分のステータス（表示専用）
                   count 回 { UTF label, UTF value }
```

**protocol は 4。** `[p2]` の 3 つは 1.2.0 で足した呪文ホイール、`[p3]` は
1.3.0 で足したアクセサリー枠 (`0x05`) と 1.4.0 で足したその操作 (`0x04`)、
`[p4]` は 1.5.0 で足したステータス表示 (`0x06`)。
**`0x04 ACCESSORY_CLICK` は protocol を上げない** — 3 を名乗る MOD が
送るだけで、受け口の無い古いプラグインは知らない ID として黙って捨てる。**サーバーは HELLO で名乗られた版より上のパケットを
一切送らない**（1 には 0x03/0x04 を、2 以下には 0x05 を、3 以下には 0x06 を送らない）ので、
`SkillKeyClient.PROTOCOL` と HELLO の値は必ず一緒に上げること。
**知らないパケット ID は黙って捨てる**（プラグインのほうが新しいことがある。例外を投げない）。

- **文字列は `DataOutputStream.writeUTF`**（2 バイト長 + modified UTF-8）。
  `FriendlyByteBuf#writeUtf` の VarInt 長とは**別物**。混ぜると静かに 1 バイトずれる。
  そのため MOD 側のペイロードは生バイトで、中身は
  `SkillKeyClient` が `DataInputStream` / `DataOutputStream` で組み立てる
- キー名は `BindKey` の `name()`（`MOD_1`。表示名の `MOD1` ではない）。
  サーバー側は大文字小文字を無視して parse する
- 物理キー ↔ `MOD_n` は **MOD の持ち物**。バニラのコントロール設定
  (カテゴリ `key.categories.mmocreative.skills`、`key.mmocreative.skill_1..12`) がそれで、
  **既定は全部未割当**。こうしておくとサーバーの保存形式は `MOD_n` のままでよく、
  MOD 側でキーを変えてもサーバーを触らなくて済む
- **プラグインが居なければ何も送らない** (`ClientPlayNetworking.canSend` が false)。
  押しても無害
- MOD 側は WELCOME / SYNC / COOLDOWN を受けて小さな表を持つだけで、HUD は描かない。
  protocol が食い違ったら**セッション中 1 回だけ**警告する

### WHEEL の細部 (MOD 側の解釈)

- **`count = 0` は「杖を持っていない」。** ホイールを閉じ、キーを押しても出さない
- **`wheelId` は杖の同一性の印。** 変わったら選択のハイライトを `selectedIndex` から作り直す。
  同じままなら、プレイヤーが操作中の選択を横から奪わない
- **`iconMaterial` は Bukkit の `Material` 名** (`BLAZE_POWDER`)。小文字がバニラのアイテム ID。
  **引けなかったら落とさず `argb` の丸で代替する** — サーバーがこのクライアントに無い
  アイテム名を寄越すことはありうる
- **`WHEEL` は「中身の更新」であると同時に「選択の更新」。** サーバー内蔵の
  スニーク + マウスホイールで選択が変わると、`wheelId` が同じで `selectedIndex` だけ
  違う `WHEEL` が来る（`SELECTED` ではない）。中身だけ見て選択を捨てると追従しない
- `SELECT` は**離した先が今の選択と違うときだけ、離した 1 回だけ**送る
  （サーバー側で 50ms 間引き）。**拒否の返事は無い**ので、
  **送った時点で選択済みだと思い込まないこと** — 思い込むと、黙って捨てられたときに
  同じ呪文をもう一度選んでも「変化なし」と判定して二度と送らなくなる。
  **通ったときだけ `SELECTED` が返る。サーバーが正**
- **`0x02 COOLDOWN` は呪文用ではない**（キーバインド専用で、載っているのは
  スキルハンドラ ID）。残りクールダウンは流れてこないので、要るなら
  `WHEEL` の `cooldownSeconds` を種にして MOD 側で数える。
  今は**静的なコスト表示にしか使っていない**
- `display` は**色コードを落としてある**ので、色は `argb` から取る。
  `argb` は Java の `int` なので**負値になる**（白 = -1）。符号なしとして扱うこと

### ACCESSORY の細部 (MOD 側の解釈)

**出し入れはサーバーが正本** (1.4.0)。MOD は**押したことしか送らない**
(`0x04 ACCESSORY_CLICK index, button`)。アイテムを動かすのは全部サーバー側で、
結果は `0x05` が送り直されてくる。**クライアント側で先に絵を変えない**
（楽観更新をすると、弾かれたときに直す手段が無い）。サーバーは**弾いたときも
必ず `0x05` を送り直す**ので、それを受けて描き直すだけでよい。

- `button` は **0 = 左クリック / 1 = 右クリック / 2 = Shift + 左クリック**。
  GLFW のボタン番号ではない（GLFW の 2 は中クリック）。**中クリックは送らない** —
  MOD 側で `/mcrpg accessory`（サーバーの GUI）を開くのに使っている。
  非 MOD 勢の唯一の経路なので残してある
- **カーソルのアイテムはバニラの持ち物画面が持っている。** MOD は触らない
  （サーバーが `InventoryView#getCursor` を見て動かす）
- **枠の外周 (余白) を押しても送らない。** 押し込みは食う（食わないと
  バニラが「外をクリックした」と解釈して持っているアイテムを捨てる）が、
  index が無いので報告するものが無い
- **効いていない枠・まだ開いていない枠も送る。** 何を許すかはサーバーの判断で、
  弾いたなら `0x05` が返ってくる
- **1 通も `0x05` を受け取っていないうちは `0x04` を送らない。** 機能が無い鯖で
  勝手に喋らないこと
- 描く位置（1.4.0 で持ち物画面の左へ移した / レシピ本との住み分け）は MOD 側の都合。
  `README.md` の「アクセサリー枠」節を参照

- **1 通も来ていないときは何も描かない。** 機能が無効な鯖・MMOItems 不在・
  古いプラグインでは 0x05 が一切来ない。**MOD 無しの人と同じ見た目**になること
- **`slots` は保存の本数、`usable` がいま効いている枠数。** 別物。
  枠が減っても中身は消えないので、`usable` を超えたぶんは `active = false` で届く。
  **隠さずに「持っているが効いていない」と分かる描き方をする**（赤い枠 + 赤いかぶせ）
- **空き枠は送られてこない。** `count` は**埋まっている枠の数**で、`slots` ではない。
  位置は各エントリの `index`。MOD 側が `slots` 本並べて `index` の位置に置き、
  残りを空きとして描く
- **`material` は Bukkit の `Material` 名**（`DIAMOND`。名前空間なし・大文字）。
  ホイールの `iconMaterial` と同じ流儀なので、引き方は `Catalog.lookupItem` に 1 本化してある
  （カタログの `minecraft:diamond_sword` 形式も同じ経路で引ける）。
  **引けなくても落とさない** — サーバーがこのクライアントに無い名前を寄越すことはありうる
- **`customModelData` は 0 が「無し」。** 1.21.4+ の
  `CustomModelData(floats, flags, strings, colors)` の floats に入れる
  （`Catalog.setLegacyCustomModelData`）
- **`display` は色コード付き**（`&6&l古の護符`）。**ホイールの `display` とは違う**
  （あちらは色コードを落としてあって色は `argb` から取る）。空文字なら素材名から作る
- **文字列は `DataInputStream#readUTF`。** `FriendlyByteBuf.readUtf()` とは非互換
  （このチャンネル全体の取り決め。上の節を参照）
- **送られてくるのは変わったときだけ。** HELLO / アクセサリー GUI を閉じたとき /
  枠数が変わったとき / RESYNC / `/mcrpg reload`。毎 tick は来ないので、
  **受け取った内容をそのまま持ち続けてよい**（切断で捨てる）

### STATS の細部 (MOD 側の解釈) — 1.5.0 / protocol 4

```
S→C  0x06 STATS  int count, count 回 { UTF label, UTF value }
```

- **`label` / `value` は色コード込みの表示用文字列。** MOD 側は**何も解釈しない**
  （数値として読まない・単位を付けない・並べ替えない）。**項目を MOD 側で決めない**のが狙いで、
  サーバーが足した行がそのまま出る。**MOD を出し直さずに項目を増やせる**
- 描くのは 2 列。**`label` が左寄せ、`value` が右寄せ**で、行の順はサーバーが送った順
- **`count = 0` は正当**で「いま出す行が無い」。受けたら表示を消す
  （前回の内容を残さない）
- **1 通も来ていないときは何も描かない。** アクセサリー枠 (`0x05`) とは独立で、
  片方だけ来る鯖でも来たほうだけを描く
- 上限は 64 行 (`MAX_STATS_ROWS`)。壊れた長さで巨大な確保をしないための歯止めで、
  仕様上の制限ではない
- **文字列は `DataInputStream#readUTF`**（このチャンネル全体の取り決め）
- 置き場所はアクセサリーのグリッドの下。**幅は文字から決める**ので
  グリッドとは揃わない。詳しくは `README.md` の「アクセサリー枠」節

サーバー側の実機確認は `/mcrpg modtest accessory`（符号化したバイト列をコンソールへ）。

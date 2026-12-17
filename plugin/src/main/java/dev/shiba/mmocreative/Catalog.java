package dev.shiba.mmocreative;

import net.Indyuce.mmoitems.MMOItems;
import net.Indyuce.mmoitems.api.ItemTier;
import net.Indyuce.mmoitems.api.Type;
import io.lumine.mythic.lib.api.item.NBTItem;
import net.Indyuce.mmoitems.api.item.template.MMOItemTemplate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;

/**
 * MMOItems の全テンプレートを走査し、protocol.md の {@code mmocreative:catalog}
 * エンコードでプレイヤーへ送る。
 *
 * <p><b>表示専用。</b> 各エントリの material/名前/CMD/item_model/lore は、
 * {@code MMOItems.plugin.getItem(type,id)} で作った<em>本物</em>の ItemStack の
 * ItemMeta から抜く。属性などの本体 NBT は送らない (本物は取り出し時にサーバーが作る)。
 */
final class Catalog {

    /** ロア 1 行の最大文字数。表示専用なので長いものは切る (protocol.md)。 */
    private static final int MAX_LORE_LINE = 256;
    /** ロアの最大行数。カタログを膨らませないための保険。 */
    private static final int MAX_LORE_LINES = 24;

    private final Plugin plugin;

    Catalog(Plugin plugin) {
        this.plugin = plugin;
    }

    /** 1 エントリ = テンプレート 1 つ分の表示情報。 */
    private record Entry(
            String type,
            String id,
            String material,
            String displayName,
            boolean hasCmd,
            int customModelData,
            boolean hasModel,
            String itemModel,
            List<String> lore,
            String typeName,
            String typeIcon,
            int typeOrder,
            int tierOrder) {

        int flags() {
            return (hasCmd ? 0x1 : 0) | (hasModel ? 0x2 : 0);
        }
    }

    /**
     * カタログを組み立ててチャンク分割で送る。
     * チャンネル未登録のプレイヤー (= MOD 非所持) には何もしない。
     */
    boolean sendTo(Player player) {
        if (!player.getListeningPluginChannels().contains(Protocol.CATALOG)) {
            // バニラ / 統合版クライアントには一切送らない。
            // MOD 入りでも hello は minecraft:register より先に届く (Fabric API は
            // JOIN イベントの後にチャンネル登録を送る) ので、ここに来るのは正常系。
            plugin.getLogger().fine(() -> player.getName()
                    + " は " + Protocol.CATALOG + " 未登録。カタログ送信を見送り");
            return false;
        }

        List<Entry> entries = collect();
        List<List<Entry>> chunks = partition(entries);
        int chunkCount = chunks.size();

        for (int i = 0; i < chunkCount; i++) {
            byte[] payload = encodeChunk(i, chunkCount, chunks.get(i));
            player.sendPluginMessage(plugin, Protocol.CATALOG, payload);
        }

        plugin.getLogger().info("catalog -> " + player.getName()
                + " : " + entries.size() + " 件 / " + chunkCount + " チャンク");
        return true;
    }

    // ------------------------------------------------------------ 収集

    private List<Entry> collect() {
        // Type は TypeManager の登録順 (LinkedHashMap)。Tier は TierManager が HashMap で
        // 順序を持たないので item-tiers.yml の記述順を採る (上が低い Tier)。
        Map<String, Integer> typeOrder = new HashMap<>();
        int i = 0;
        for (Type type : MMOItems.plugin.getTypes().getAll()) {
            typeOrder.put(type.getId(), i++);
        }
        Map<String, Integer> tierOrder = loadTierOrder();

        List<Entry> out = new ArrayList<>();
        for (MMOItemTemplate template : MMOItems.plugin.getTemplates().collectTemplates()) {
            Entry entry = toEntry(template, typeOrder, tierOrder);
            if (entry != null) {
                out.add(entry);
            }
        }
        // 種別 → Tier (低い順) → ID。クライアントはこの順のまま並べる。
        out.sort(Comparator.comparingInt(Entry::typeOrder)
                .thenComparingInt(Entry::tierOrder)
                .thenComparing(Entry::id));
        // **MMOItems の後ろに SRPG の呪文スクロールを足す。** 並べ替えの後に足すのは、
        // タブの並びを「MMOItems の種別 → スクロール」に固定したいから
        // (typeOrder は MMOItems の登録順なので、混ぜると位置が版によって動く)
        out.addAll(scrollEntries());
        out.addAll(eggEntries());
        return out;
    }

    /**
     * SRPG の呪文スクロール。SRPG が居なければ空。
     *
     * <p><b>MMOItems のテンプレートではない</b>ので {@link #toEntry} は通らない。
     * 表示に要るもの（素材・名前・ロア・model）は SRPG が作った実物から抜く。
     * 取り出しのときも {@code Type.get()} を通さず
     * {@link SrpgScrolls#create} で作り直す（{@link BridgeListener}）。
     */
    private List<Entry> scrollEntries() {
        List<Entry> out = new ArrayList<>();
        // **存在確認より先に SrpgScrolls へ触らない。** SRPG が入っていない環境では
        // McRpgPlugin が解決できず NoClassDefFoundError になる
        if (Bukkit.getPluginManager().getPlugin("SRPG") == null) {
            return out;
        }
        try {
            if (!SrpgScrolls.available()) {
                return out;
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("SRPG のスクロールを読めなかった: " + t);
            return out;
        }
        int order = Integer.MAX_VALUE - 1;   // 常に MMOItems の後ろ
        int index = 0;
        for (SrpgScrolls.Scroll scroll : SrpgScrolls.all()) {
            ItemStack item = scroll.item();
            ItemMeta meta = item.getItemMeta();
            boolean hasCmd = meta != null && meta.hasCustomModelData();
            boolean hasModel = meta != null && meta.hasItemModel();
            out.add(new Entry(
                    SrpgScrolls.TYPE,
                    scroll.id(),
                    keyString(item.getType().getKey()),
                    displayNameOf(meta, SrpgScrolls.TYPE, scroll.id()),
                    hasCmd, hasCmd ? meta.getCustomModelData() : 0,
                    hasModel, hasModel ? keyString(meta.getItemModel()) : "",
                    loreOf(meta),
                    SrpgScrolls.TYPE_NAME, SrpgScrolls.TYPE_ICON,
                    order, index++));      // tierOrder に読み順を入れて spells.yml の並びを保つ
        }
        plugin.getLogger().info("catalog: 呪文スクロール " + out.size() + " 件を足した");
        return out;
    }

    /**
     * MythicMobs のスポーンエッグ。MythicMobs が居なければ空。
     *
     * <p><b>開発者用のタブ。</b>毎回 {@code /mm egg get <名前>} と打つ代わりに、
     * クリエイティブ画面から掴めるようにするためのもの。
     *
     * <p>表示に要るもの（素材・名前・model）は<b>MythicMobs が作った実物から抜く</b>。
     * 取り出しのときも {@link MythicEggs#create} で作り直す（{@link BridgeListener}）。
     */
    private List<Entry> eggEntries() {
        List<Entry> out = new ArrayList<>();
        // **存在確認より先に MythicEggs へ触らない。** MythicMobs が入っていない環境では
        // MythicBukkit が解決できず NoClassDefFoundError になる
        if (Bukkit.getPluginManager().getPlugin("MythicMobs") == null) {
            return out;
        }
        try {
            if (!MythicEggs.available()) {
                return out;
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("MythicMobs の卵を読めなかった: " + t);
            return out;
        }
        int order = Integer.MAX_VALUE;       // スクロールのさらに後ろ（いちばん右のタブ）
        int index = 0;
        for (MythicEggs.Egg egg : MythicEggs.all()) {
            ItemStack item = egg.item();
            ItemMeta meta = item.getItemMeta();
            boolean hasCmd = meta != null && meta.hasCustomModelData();
            boolean hasModel = meta != null && meta.hasItemModel();
            out.add(new Entry(
                    MythicEggs.TYPE,
                    egg.id(),
                    keyString(item.getType().getKey()),
                    egg.displayName(),
                    hasCmd, hasCmd ? meta.getCustomModelData() : 0,
                    hasModel, hasModel ? keyString(meta.getItemModel()) : "",
                    loreOf(meta),
                    MythicEggs.TYPE_NAME, MythicEggs.TYPE_ICON,
                    order, index++));      // tierOrder に読み順を入れて yml の並びを保つ
        }
        plugin.getLogger().info("catalog: MythicMobs の卵 " + out.size() + " 件を足した");
        return out;
    }

    /** item-tiers.yml のトップレベルキー順。無ければ空 (全部 -1 扱い)。 */
    private Map<String, Integer> loadTierOrder() {
        Map<String, Integer> order = new HashMap<>();
        File file = new File(MMOItems.plugin.getDataFolder(), "item-tiers.yml");
        if (!file.isFile()) {
            return order;
        }
        int i = 0;
        for (String key : YamlConfiguration.loadConfiguration(file).getKeys(false)) {
            order.put(key.toUpperCase(Locale.ROOT), i++);
        }
        return order;
    }

    private Entry toEntry(MMOItemTemplate template, Map<String, Integer> typeOrder,
            Map<String, Integer> tierOrder) {
        Type type = template.getType();
        String typeId = type.getId();   // 例 "SWORD"。Type.get(String) が enumName 正規化して引ける綴り
        String id = template.getId();   // 例 "CUTLASS"

        ItemStack display;
        try {
            // 本物の表示 ItemStack。RNG ステータス等は表示に使わないが、
            // material/名前/model/lore を「実物どおり」に出すため本物から抜く。
            display = MMOItems.plugin.getItem(type, id);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.FINE,
                    () -> "getItem 失敗、カタログから除外: " + typeId + "." + id + " (" + e.getMessage() + ")");
            return null;
        }
        if (display == null || display.getType().isAir()) {
            return null;
        }

        String material = keyString(display.getType().getKey()); // "minecraft:diamond_sword"

        ItemMeta meta = display.getItemMeta();
        String displayName = displayNameOf(meta, typeId, id);

        boolean hasCmd = meta != null && meta.hasCustomModelData();
        int cmd = hasCmd ? meta.getCustomModelData() : 0;

        boolean hasModel = meta != null && meta.hasItemModel();
        String itemModel = hasModel ? keyString(meta.getItemModel()) : "";

        List<String> lore = loreOf(meta);

        // タブ名は Type の表示名 (色コードは落とす)。アイコンは Type に設定された素材。
        String typeName = ChatColor.stripColor(type.getName());
        if (typeName == null || typeName.isBlank()) {
            typeName = typeId;
        }
        ItemStack typeItem = type.getItem();
        String typeIcon = typeItem == null ? material : keyString(typeItem.getType().getKey());

        // Tier は本物の NBT (MMOITEMS_TIER) から引く。無ければ -1 で先頭に来る。
        int tierIdx = -1;
        ItemTier tier = ItemTier.ofItem(NBTItem.get(display));
        if (tier != null) {
            tierIdx = tierOrder.getOrDefault(tier.getId().toUpperCase(Locale.ROOT), Integer.MAX_VALUE);
        }

        return new Entry(typeId, id, material, displayName, hasCmd, cmd, hasModel, itemModel, lore,
                typeName, typeIcon, typeOrder.getOrDefault(typeId, Integer.MAX_VALUE), tierIdx);
    }

    /** 名前は JSON テキストで送る (色つき名を保つ)。protocol.md は「JSON or 平文」を許す。 */
    private static String displayNameOf(ItemMeta meta, String typeId, String id) {
        if (meta != null && meta.hasDisplayName()) {
            Component name = meta.displayName();
            if (name != null) {
                return GsonComponentSerializer.gson().serialize(name);
            }
        }
        // 名前が無い素材でも空にはしない。フォールバックも JSON テキストにして扱いを一本化。
        return GsonComponentSerializer.gson().serialize(Component.text(typeId + " " + id));
    }

    /**
     * ロアは名前と同じく JSON テキストで送る (色・italic=false を保つ。平文だと
     * クライアント側でバニラ既定の紫イタリックになる)。長い行と行数を切る。
     */
    private static List<String> loreOf(ItemMeta meta) {
        List<String> out = new ArrayList<>();
        if (meta == null || !meta.hasLore()) {
            return out;
        }
        List<Component> lore = meta.lore();
        if (lore == null) {
            return out;
        }
        for (Component line : lore) {
            if (out.size() >= MAX_LORE_LINES) {
                break;
            }
            String plain = PlainTextComponentSerializer.plainText().serialize(line);
            if (plain.length() > MAX_LORE_LINE) {
                // 長すぎる行だけ平文に落として切る (装飾より上限を優先)
                out.add(plain.substring(0, MAX_LORE_LINE));
                continue;
            }
            out.add(GsonComponentSerializer.gson().serialize(line));
        }
        return out;
    }

    private static String keyString(NamespacedKey key) {
        return key == null ? "minecraft:air" : key.toString();
    }

    // ------------------------------------------------------------ 分割

    /**
     * エントリを protocol.md のチャンク上限 (件数 / バイト) で分ける。
     * chunkCount をヘッダに書くため、送信の前に全件を分け切る。
     * 0 件でも 1 チャンク送る (クライアントが「揃った」と判断できるように)。
     */
    private static List<List<Entry>> partition(List<Entry> entries) {
        List<List<Entry>> chunks = new ArrayList<>();
        List<Entry> current = new ArrayList<>();
        int currentBytes = chunkHeaderReserve();

        for (Entry entry : entries) {
            int entryBytes = measure(entry);
            boolean full = current.size() >= Protocol.MAX_ENTRIES_PER_CHUNK
                    || (!current.isEmpty() && currentBytes + entryBytes > Protocol.MAX_CHUNK_BYTES);
            if (full) {
                chunks.add(current);
                current = new ArrayList<>();
                currentBytes = chunkHeaderReserve();
            }
            current.add(entry);
            currentBytes += entryBytes;
        }
        chunks.add(current); // 末尾 (0 件でもここで 1 つ入る)
        return chunks;
    }

    /** schema/chunkIndex/chunkCount/entryCount の 4 VarInt ぶんを粗く見込む。 */
    private static int chunkHeaderReserve() {
        return 4 * 5;
    }

    private static int measure(Entry entry) {
        Protocol.Buf buf = new Protocol.Buf();
        writeEntry(buf, entry);
        return buf.size();
    }

    // ------------------------------------------------------------ エンコード

    private static byte[] encodeChunk(int chunkIndex, int chunkCount, List<Entry> entries) {
        Protocol.Buf buf = new Protocol.Buf();
        buf.writeVarInt(Protocol.SCHEMA);
        buf.writeVarInt(chunkIndex);
        buf.writeVarInt(chunkCount);
        buf.writeVarInt(entries.size());
        for (Entry entry : entries) {
            writeEntry(buf, entry);
        }
        return buf.toBytes();
    }

    /** protocol.md の 1 エントリ分。フィールド順は仕様そのまま。 */
    private static void writeEntry(Protocol.Buf buf, Entry entry) {
        buf.writeString(entry.type());
        buf.writeString(entry.id());
        buf.writeString(entry.material());
        buf.writeString(entry.displayName());
        buf.writeVarInt(entry.flags());
        if (entry.hasCmd()) {
            buf.writeVarInt(entry.customModelData());
        }
        if (entry.hasModel()) {
            buf.writeString(entry.itemModel());
        }
        buf.writeVarInt(entry.lore().size());
        for (String line : entry.lore()) {
            buf.writeString(line);
        }
        // schema 2: タブ分け用
        buf.writeString(entry.typeName());
        buf.writeString(entry.typeIcon());
    }
}

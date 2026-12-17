package dev.shiba.mmocreative;

import net.Indyuce.mmoitems.MMOItems;
import net.Indyuce.mmoitems.api.Type;
import org.bukkit.GameMode;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

/**
 * MOD との受け口と、クリエイティブ取り出しの差し替え。
 *
 * <p>カタログ送信のきっかけは 3 つ (protocol.md / 依頼):
 * <ul>
 *   <li>{@code mmocreative:catalog} チャンネルの登録 ({@link PlayerRegisterChannelEvent})</li>
 *   <li>{@code mmocreative:hello} の受信</li>
 *   <li>{@code mmocreative:refresh} の受信</li>
 * </ul>
 * 入室時は登録と hello がほぼ同時に来るので、二重送信を短いデバウンスで畳む。
 */
final class BridgeListener implements Listener, PluginMessageListener {

    /** 同じプレイヤーへのカタログ再送を畳む最短間隔 (ミリ秒)。登録 + hello の重複対策。 */
    private static final long RESEND_DEBOUNCE_MS = 750L;

    private final Plugin plugin;
    private final Catalog catalog;

    /** hello を通したプレイヤー → MOD の protocol 版。診断用。 */
    private final Map<UUID, Integer> modUsers = new HashMap<>();
    private final Map<UUID, Long> lastSent = new HashMap<>();

    BridgeListener(Plugin plugin, Catalog catalog) {
        this.plugin = plugin;
        this.catalog = catalog;
    }

    // ------------------------------------------------------------ チャンネル登録

    @EventHandler
    public void onRegisterChannel(PlayerRegisterChannelEvent event) {
        if (!Protocol.CATALOG.equals(event.getChannel())) {
            return;
        }
        // MOD 在席の一次シグナル。hello を待たずに一度押し出す。
        sendCatalog(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        modUsers.remove(id);
        lastSent.remove(id);
    }

    // ------------------------------------------------------------ 受信 (C→S)

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        try {
            if (Protocol.HELLO.equals(channel)) {
                Protocol.Reader reader = new Protocol.Reader(message);
                int protocolVersion = reader.hasRemaining() ? reader.readVarInt() : 0;
                modUsers.put(player.getUniqueId(), protocolVersion);
                plugin.getLogger().info(player.getName()
                        + " の MOD を検出 (protocol " + protocolVersion + ")");
                sendCatalog(player);
            } else if (Protocol.REFRESH.equals(channel)) {
                sendCatalog(player);
            }
        } catch (RuntimeException e) {
            // 壊れたパケットで落とさない。診断用に 1 行だけ残す。
            plugin.getLogger().fine(() -> "壊れた " + channel + " パケット ("
                    + player.getName() + "): " + e.getMessage());
        }
    }

    private void sendCatalog(Player player) {
        long now = System.currentTimeMillis();
        Long last = lastSent.get(player.getUniqueId());
        if (last != null && now - last < RESEND_DEBOUNCE_MS) {
            return; // 登録 + hello の二重送信を畳む
        }
        // 実際に送れたときだけ時刻を刻む。hello 時点ではチャンネル未登録で
        // 送れないことがあり、そこで刻むと直後の PlayerRegisterChannelEvent が
        // デバウンスに飲まれてカタログが一度も届かなくなる。
        if (catalog.sendTo(player)) {
            lastSent.put(player.getUniqueId(), now);
        }
    }

    // ------------------------------------------------------------ 取り出しの差し替え

    /**
     * クリエイティブでスロットへ置かれた ItemStack のマーカーを見て、あれば本物へ差し替える。
     * {@link InventoryCreativeEvent} 自体がクリエイティブ限定だが、gamemode も一応確認する。
     * クライアント由来 NBT は type/id 以外一切信用しない (本物はサーバーが作り直す)。
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onCreativePull(InventoryCreativeEvent event) {
        HumanEntity who = event.getWhoClicked();
        if (!(who instanceof Player player)) {
            return;
        }
        if (player.getGameMode() != GameMode.CREATIVE) {
            return;
        }
        // MOD を入れている (= チャンネル登録済み) プレイヤーだけを対象にする。
        if (!player.getListeningPluginChannels().contains(Protocol.CATALOG)) {
            return;
        }

        Nms.Marker marker = Nms.readMarker(event.getCursor());
        if (marker == null) {
            return; // マーカーが無ければ通常のクリエイティブ操作
        }

        // **SRPG の呪文スクロールは MMOItems ではない。** Type.get() を通さずに作り直す
        if (SrpgScrolls.TYPE.equals(marker.type())) {
            // 定数の比較まではクラスを読まない。**中身に触る前に存在確認する**
            if (plugin.getServer().getPluginManager().getPlugin("SRPG") == null) {
                return;
            }
            ItemStack scroll = SrpgScrolls.create(marker.id());
            if (scroll == null) {
                plugin.getLogger().fine(() -> "未知の呪文スクロール: " + marker.id());
                return;
            }
            event.setCursor(scroll);
            resend(player);
            return;
        }

        // **MythicMobs の卵も MMOItems ではない。** 卵は向こうに作らせる
        if (MythicEggs.TYPE.equals(marker.type())) {
            // 定数の比較まではクラスを読まない。**中身に触る前に存在確認する**
            if (plugin.getServer().getPluginManager().getPlugin("MythicMobs") == null) {
                return;
            }
            ItemStack egg = MythicEggs.create(marker.id());
            if (egg == null) {
                plugin.getLogger().fine(() -> "未知の MythicMob: " + marker.id());
                return;
            }
            event.setCursor(egg);
            resend(player);
            return;
        }

        Type type = Type.get(marker.type()); // enumName 正規化して登録 id で引く
        if (type == null) {
            plugin.getLogger().fine(() -> "未知の type のマーカー: " + marker.type() + "." + marker.id());
            return;
        }
        if (!MMOItems.plugin.getTemplates().hasTemplate(type, marker.id())) {
            plugin.getLogger().fine(() -> "未知の template のマーカー: " + marker.type() + "." + marker.id());
            return;
        }

        ItemStack real;
        try {
            real = MMOItems.plugin.getItem(type, marker.id());
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.FINE,
                    () -> "getItem 失敗: " + marker.type() + "." + marker.id() + " (" + e.getMessage() + ")");
            return;
        }
        if (real == null || real.getType().isAir()) {
            return;
        }
        event.setCursor(real);
        resend(player);
    }

    /**
     * 差し替えた本物をクライアントへ送り直す。
     *
     * <p>Paper は {@link InventoryCreativeEvent} でカーソルを差し替えても、クライアントへ
     * 差し替え後のアイテムを送らない (setRemoteSlot に本物を入れてしまうので
     * broadcastChanges が差分無しと判断する。送るのはキャンセル時だけ)。
     * 放置すると<b>クライアント側には表示用の仮アイテムが残り続ける</b>ので、
     * 次 tick でインベントリを丸ごと送り直す。
     */
    private void resend(Player player) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                player.updateInventory();
            }
        });
    }
}

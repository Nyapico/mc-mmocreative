package dev.shiba.mmocreative;

import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.Messenger;

/**
 * Fabric クライアント MOD の「サーバー側の相棒」。
 *
 * <p>担うのは 2 つだけ:
 * <ol>
 *   <li><b>カタログ送信</b> — MOD 在席プレイヤーへ全 MMOItems テンプレートの表示情報を
 *       {@code mmocreative:catalog} で押し出す ({@link Catalog})。</li>
 *   <li><b>取り出しの差し替え</b> — クリエイティブで置かれたマーカー付きアイテムを、
 *       サーバー生成の本物へ差し替える ({@link BridgeListener})。</li>
 * </ol>
 *
 * <p>バニラ / 統合版クライアントには一切送らない。チャンネルを登録した = MOD 所持の
 * プレイヤーだけが対象。
 */
public final class MMOCreativeBridge extends JavaPlugin {

    @Override
    public void onEnable() {
        // MMOItems はカタログ生成と本物生成に必須。depend にしてあるが一応確認する。
        if (getServer().getPluginManager().getPlugin("MMOItems") == null) {
            getLogger().severe("MMOItems が見つからない。無効化する。");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Catalog catalog = new Catalog(this);
        BridgeListener listener = new BridgeListener(this, catalog);

        Messenger messenger = getServer().getMessenger();
        // カタログは S→C の送信のみ。hello / refresh は C→S の受信のみ。
        messenger.registerOutgoingPluginChannel(this, Protocol.CATALOG);
        messenger.registerIncomingPluginChannel(this, Protocol.HELLO, listener);
        messenger.registerIncomingPluginChannel(this, Protocol.REFRESH, listener);

        getServer().getPluginManager().registerEvents(listener, this);

        getLogger().info("MMOCreativeBridge 有効化。channels: "
                + Protocol.CATALOG + " (out), "
                + Protocol.HELLO + " / " + Protocol.REFRESH + " (in)");
    }

    @Override
    public void onDisable() {
        Messenger messenger = getServer().getMessenger();
        messenger.unregisterOutgoingPluginChannel(this);
        messenger.unregisterIncomingPluginChannel(this);
    }
}

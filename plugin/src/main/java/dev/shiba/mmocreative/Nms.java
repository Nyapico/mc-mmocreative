package dev.shiba.mmocreative;

import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.component.CustomData;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;

/**
 * custom_data コンポーネントの読み取りだけを担う NMS の薄い層。
 *
 * <p><b>なぜ NMS が要るか。</b> クライアントが埋めるマーカーは
 * {@code minecraft:custom_data} の <em>トップレベル</em>キー {@code mmocreative} にある
 * (protocol.md)。Paper の {@code PersistentDataContainer} が読めるのは custom_data の中の
 * {@code PublicBukkitValues} サブ compound だけで、トップレベルの他キーは見えない。
 * さらに Paper 1.21.8 の公開 API {@code DataComponentTypes} には {@code CUSTOM_DATA} が
 * 無い (javap で確認済み。CUSTOM_MODEL_DATA/ITEM_MODEL/LORE はあるが CUSTOM_DATA は非公開)。
 * よってトップレベル custom_data を読むには NMS を通すしかない。
 *
 * <p><b>バージョン依存はこの 1 ファイルに閉じ込める。</b> ビルドは稼働中サーバーの
 * {@code versions/<ver>/paper-<ver>.jar} に対して行う (build.sh が付ける)。サーバーを
 * 上げてこの NMS 形が変わったら、ここだけ直せばよい。Paper 実行時は Mojang マッピングなので
 * クラス名・メソッド名はこのソースの綴りのまま動く。
 *
 * <p><b>読むだけ。</b> クライアント由来 NBT は type/id の 2 文字列しか見ず、値は捨てて
 * サーバーが本物を作り直す (偽造防止)。
 */
final class Nms {

    private Nms() {}

    /** custom_data の {@code mmocreative:{type,id}} を読む。無ければ {@code null}。 */
    static Marker readMarker(ItemStack bukkit) {
        if (bukkit == null || bukkit.getType().isAir()) {
            return null;
        }
        net.minecraft.world.item.ItemStack nms = CraftItemStack.asNMSCopy(bukkit);
        CustomData data = nms.get(DataComponents.CUSTOM_DATA);
        if (data == null) {
            return null;
        }
        CompoundTag root = data.copyTag();
        if (!root.contains(Protocol.MARKER_KEY)) {
            return null;
        }
        // 1.21.8 の CompoundTag ゲッタは Optional を返す。*Or / *OrEmpty で既定を与える。
        CompoundTag marker = root.getCompoundOrEmpty(Protocol.MARKER_KEY);
        String type = marker.getStringOr("type", "");
        String id = marker.getStringOr("id", "");
        if (type.isEmpty() || id.isEmpty()) {
            return null;
        }
        return new Marker(type, id);
    }

    /** クライアントが主張する type/id。値の正しさは呼び出し側が MMOItems で検証する。 */
    record Marker(String type, String id) {}
}

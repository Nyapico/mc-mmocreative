package dev.shiba.mmocreative;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;

/**
 * MythicMobs の<b>スポーンエッグ</b>をカタログへ相乗りさせる口。
 * <b>開発者用</b>——毎回 {@code /mm egg get <名前>} と打たずに、
 * クリエイティブ画面から掴んで置けるようにするためのもの。
 *
 * <h2>MOD 側の改修は要らない</h2>
 * カタログのタブは<b>種別 ID ごとに自動で作られる</b>ので、
 * {@link #TYPE} を新しい綴りにするだけでタブが 1 枚生える
 * （呪文スクロール {@link SrpgScrolls} を足したときと同じ）。
 *
 * <h2>MythicMobs が居なくても壊れない</h2>
 * <b>MythicMobs のクラスに触るのはこの 1 ファイルだけ。</b>そして
 * <b>呼ぶ側は「MythicMobs が入っているか」を確かめてからでないとここに触ってはいけない</b>——
 * 入っていないサーバーでは {@code MythicBukkit} が解決できず、
 * <b>触った瞬間に NoClassDefFoundError</b> になる（{@link #available()} の中で
 * try/catch しても、メソッドの検証で落ちるので間に合わない。
 * {@link SrpgScrolls} で実際に踏んだ罠）。
 * 存在確認は {@link #installed()}。{@link #TYPE} のような定数は
 * コンパイル時に埋め込まれるので、参照してもクラスは読まれない。
 *
 * <h2>卵は MythicMobs に作らせる</h2>
 * {@code EggManager#createMythicEgg} が返すものをそのまま使う。
 * <b>こちらで NBT を組まない</b>——{@code MYTHIC_EGG} タグの綴りが変わったら
 * 向こうの実装に追随するしかなく、真似ると静かに壊れる。
 */
final class MythicEggs {

    /** カタログ上の種別 ID。<b>MMOItems の Type と衝突しない綴りにすること。</b> */
    static final String TYPE = "MYTHIC_EGG";

    /** タブの見出しとアイコン。 */
    static final String TYPE_NAME = "Mythic";
    static final String TYPE_ICON = "minecraft:zombie_spawn_egg";

    private MythicEggs() {
    }

    /**
     * MythicMobs が入っているか。<b>このクラスの他のメソッドを呼ぶ前に必ず確かめる。</b>
     * ここだけは MythicMobs のクラスに触らないので、入っていない環境でも安全に呼べる。
     */
    static boolean installed() {
        Plugin mm = Bukkit.getPluginManager().getPlugin("MythicMobs");
        return mm != null && mm.isEnabled();
    }

    /** API が引けるか。<b>{@link #installed()} が true のときだけ呼ぶ。</b> */
    static boolean available() {
        try {
            return io.lumine.mythic.bukkit.MythicBukkit.inst() != null
                    && io.lumine.mythic.bukkit.MythicBukkit.inst().getMobManager() != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 1 件ぶんの材料。カタログのエントリはこれを見て組む。 */
    record Egg(String id, String displayName, ItemStack item) {
    }

    /**
     * 出せる卵全部。MythicMobs が居なければ空。
     *
     * <p>順番は {@code getMobTypes()} が返す順そのまま。
     * <b>名前で並べ替えない</b>——yml の読み順のままのほうが、
     * 自分で足した mob が固まって見えて探しやすい。
     */
    static List<Egg> all() {
        List<Egg> out = new ArrayList<>();
        if (!installed() || !available()) {
            return out;
        }
        var mobs = io.lumine.mythic.bukkit.MythicBukkit.inst().getMobManager().getMobTypes();
        var eggs = io.lumine.mythic.bukkit.MythicBukkit.inst().getMobManager().getEggManager();
        for (io.lumine.mythic.api.mobs.MythicMob mob : mobs) {
            try {
                ItemStack item = eggs.createMythicEgg(mob).getItemStack();
                if (item == null || item.getType().isAir()) {
                    continue;
                }
                out.add(new Egg(mob.getInternalName(), nameOf(mob), item));
            } catch (Throwable t) {
                // **1 体の失敗で全部を落とさない。** mob は yml 由来で、
                // 壊れた 1 件があってもタブ自体は出したい
                Bukkit.getLogger().warning("[MMOCreativeBridge] 卵を作れない mob: "
                        + mob.getInternalName() + " (" + t + ")");
            }
        }
        return out;
    }

    /**
     * 取り出しのときに本物を作る。<b>クライアントから来た NBT は使わない</b>
     * （MMOItems・スクロールと同じ流儀で、mob の名前だけを見て作り直す）。
     * その mob が消えていれば null。
     */
    static ItemStack create(String mobId) {
        if (!installed() || !available()) {
            return null;
        }
        var mob = io.lumine.mythic.bukkit.MythicBukkit.inst().getMobManager().getMythicMob(mobId);
        if (mob == null || mob.isEmpty()) {
            return null;
        }
        try {
            return io.lumine.mythic.bukkit.MythicBukkit.inst().getMobManager()
                    .getEggManager().createMythicEgg(mob.get()).getItemStack();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * タブに出す名前。<b>{@code Display} があればそれ、無ければ内部名。</b>
     *
     * <p>{@code getDisplayName()} は {@code PlaceholderString} なので、
     * <b>プレースホルダを解決せずに文字列化する</b>（カタログを組む時点では
     * 対象のエンティティが居らず、解決しようがない）。
     */
    private static String nameOf(io.lumine.mythic.api.mobs.MythicMob mob) {
        try {
            var display = mob.getDisplayName();
            if (display != null) {
                String s = display.get();
                if (s != null && !s.isBlank()) {
                    return s;
                }
            }
        } catch (Throwable ignored) {
            // 解決できないなら内部名で十分（開発者向けの画面なので）
        }
        return mob.getInternalName();
    }
}

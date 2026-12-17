package dev.shiba.mmocreative;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;

/**
 * SRPG プラグイン（{@code /opt/mcrpg}）の<b>呪文スクロール</b>をカタログへ相乗りさせる口。
 *
 * <h2>なぜ MMOItems ではないのに載せるのか</h2>
 * スクロールは<b>プラグインが {@code spells.yml} から毎回組み立てる</b>アイテムで、
 * MMOItems のテンプレートが無い（数値を焼き込むと、調整したときに
 * すでに配ったぶんだけ古い表示のまま残る）。だがクリエイティブから出したいものである以上、
 * <b>タブに出ないと「/mcrpg scroll を覚えている人しか出せない」</b>ことになる。
 *
 * <h2>SRPG が居なくても壊れない</h2>
 * <b>SRPG のクラスに触るのはこの 1 ファイルだけ。</b>そして
 * <b>呼ぶ側は「SRPG が入っているか」を確かめてからでないとここに触ってはいけない</b>——
 * 入っていないサーバーでは {@code McRpgPlugin} が解決できず、
 * <b>触った瞬間に NoClassDefFoundError</b> になる（{@link #available()} の中で
 * try/catch しても、メソッドの検証で落ちるので間に合わない）。
 * 存在確認は {@link #installed()}、または呼ぶ側の
 * {@code getPluginManager().getPlugin("SRPG") == null} で行う。
 * {@link #TYPE} のような定数はコンパイル時に埋め込まれるので、参照してもクラスは読まれない。
 *
 * <h2>タブの識別子</h2>
 * {@link #TYPE} は MMOItems の Type と<b>ぶつからない綴り</b>にしてある。
 * カタログのタブはこの文字列ごとに作られ、取り出しのときも
 * {@code Type.get()} を通さずここで処理する。
 */
final class SrpgScrolls {

    /** カタログ上の種別 ID。<b>MMOItems の Type と衝突しない綴りにすること。</b> */
    static final String TYPE = "SRPG_SCROLL";

    /** タブの見出しとアイコン。 */
    static final String TYPE_NAME = "スクロール";
    static final String TYPE_ICON = "minecraft:paper";

    private SrpgScrolls() {
    }

    /**
     * SRPG プラグインが入っているか。<b>このクラスの他のメソッドを呼ぶ前に必ず確かめる。</b>
     * ここだけは SRPG のクラスに触らないので、入っていない環境でも安全に呼べる。
     */
    static boolean installed() {
        Plugin srpg = Bukkit.getPluginManager().getPlugin("SRPG");
        return srpg != null && srpg.isEnabled();
    }

    /** SRPG が動いていて、期待する型か。<b>{@link #installed()} が true のときだけ呼ぶ。</b> */
    static boolean available() {
        Plugin srpg = Bukkit.getPluginManager().getPlugin("SRPG");
        return srpg instanceof dev.shiba.mcrpg.McRpgPlugin && srpg.isEnabled();
    }

    private static dev.shiba.mcrpg.McRpgPlugin srpg() {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("SRPG");
        return plugin instanceof dev.shiba.mcrpg.McRpgPlugin mcrpg && mcrpg.isEnabled() ? mcrpg : null;
    }

    /** 1 件ぶんの材料。カタログのエントリはこれを見て組む。 */
    record Scroll(String id, ItemStack item) {
    }

    /**
     * 出せるスクロール全部。SRPG が居なければ空。
     *
     * <p>順番は {@code spells.yml} の並びそのまま（{@code SpellRegistry} が
     * LinkedHashMap で読み順を保つ）。<b>タブの中の並びが yml と一致していると探しやすい。</b>
     */
    static List<Scroll> all() {
        dev.shiba.mcrpg.McRpgPlugin plugin = srpg();
        List<Scroll> out = new ArrayList<>();
        if (plugin == null) {
            return out;
        }
        for (dev.shiba.mcrpg.spell.Spell spell : plugin.getSpells().all()) {
            ItemStack item = plugin.getSpellScrolls().create(spell);
            if (item != null && !item.getType().isAir()) {
                out.add(new Scroll(spell.getId(), item));
            }
        }
        return out;
    }

    /**
     * 取り出しのときに本物を作る。<b>クライアントから来た NBT は使わない</b>
     * （MMOItems 側と同じ流儀で、呪文 ID だけを見て作り直す）。
     * 呪文が {@code spells.yml} から消えていれば null。
     */
    static ItemStack create(String spellId) {
        dev.shiba.mcrpg.McRpgPlugin plugin = srpg();
        if (plugin == null) {
            return null;
        }
        dev.shiba.mcrpg.spell.Spell spell = plugin.getSpells().get(spellId);
        return spell == null ? null : plugin.getSpellScrolls().create(spell);
    }
}

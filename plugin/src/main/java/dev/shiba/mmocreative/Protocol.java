package dev.shiba.mmocreative;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * ワイヤープロトコル (docs/protocol.md) の定数とエンコーダ。
 *
 * <p><b>素の FriendlyByteBuf を手書きで再現する。</b> Paper/NMS の ItemStack
 * ストリームコーデックには一切依存しない (バージョン差で壊れるため)。文字列は
 * 「VarInt でバイト長 → UTF-8 バイト列」、整数は Minecraft の VarInt。
 * Fabric 側の {@code FriendlyByteBuf.readVarInt()/readUtf()} とバイト単位で一致する。
 *
 * <p>mcrpg の {@code ModChannel} は {@code DataOutputStream}(writeInt/writeUTF) を
 * 使っているが、あれは Java 独自形式なので Fabric の FriendlyByteBuf とは合わない。
 * こちらは MOD と直接読み合うので MC 形式で書く。
 */
final class Protocol {

    static final String HELLO = "mmocreative:hello";     // C→S
    static final String CATALOG = "mmocreative:catalog"; // S→C
    static final String REFRESH = "mmocreative:refresh"; // C→S

    /** カタログのスキーマ版。互換を壊す変更をしたときだけ上げる。 */
    static final int SCHEMA = 2;

    /** 1 チャンクに詰める最大件数。protocol.md の目安「100 件程度」。 */
    static final int MAX_ENTRIES_PER_CHUNK = 100;

    /**
     * 1 チャンクのペイロード上限 (バイト)。protocol.md の目安「~28KB」。
     * プラグインメッセージの実上限より十分小さく取る。
     */
    static final int MAX_CHUNK_BYTES = 28 * 1024;

    private Protocol() {}

    /** custom_data の名前空間サブキー。protocol.md の {@code {mmocreative:{type,id}}}。 */
    static final String MARKER_KEY = "mmocreative";

    // ---------------------------------------------------------------- 書き込み

    /** FriendlyByteBuf 互換のバイト列ライター。 */
    static final class Buf {
        private final ByteArrayOutputStream out;

        Buf() {
            this.out = new ByteArrayOutputStream(256);
        }

        /** Minecraft VarInt (符号なし LEB128, 7bit 群 + 継続ビット)。 */
        void writeVarInt(int value) {
            while ((value & ~0x7F) != 0) {
                out.write((value & 0x7F) | 0x80);
                value >>>= 7;
            }
            out.write(value);
        }

        /** FriendlyByteBuf の String: VarInt(バイト長) + UTF-8 バイト列。 */
        void writeString(String s) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            writeVarInt(b.length);
            out.write(b, 0, b.length);
        }

        int size() {
            return out.size();
        }

        byte[] toBytes() {
            return out.toByteArray();
        }
    }

    // ---------------------------------------------------------------- 読み込み

    /** 受信ペイロードの VarInt リーダ。壊れた入力では例外を投げる (呼び出し側で握る)。 */
    static final class Reader {
        private final byte[] data;
        private int pos;

        Reader(byte[] data) {
            this.data = data;
        }

        int readVarInt() {
            int value = 0;
            int shift = 0;
            int b;
            do {
                if (pos >= data.length) {
                    throw new IllegalStateException("VarInt truncated");
                }
                b = data[pos++] & 0xFF;
                value |= (b & 0x7F) << shift;
                shift += 7;
                if (shift > 35) {
                    throw new IllegalStateException("VarInt too big");
                }
            } while ((b & 0x80) != 0);
            return value;
        }

        boolean hasRemaining() {
            return pos < data.length;
        }
    }
}

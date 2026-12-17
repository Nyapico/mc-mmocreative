package com.mmocreative.client;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Skill key bindings for the SRPG plugin (channel {@code mcrpg:keys}).
 *
 * <p><b>The plugin's {@code dev.shiba.mcrpg.bind.ModChannel} javadoc is the source
 * of truth for this protocol.</b> Everything here mirrors it:
 *
 * <pre>
 * C -&gt; S   0x00 HELLO    int protocol, UTF modVersion
 *          0x01 KEY      UTF keyName          ("MOD_1" .. "MOD_12")
 *          0x02 RESYNC   -
 *          0x03 SELECT   UTF spellId                                  (protocol 2)
 *          0x04 ACCESSORY_CLICK int index, int button                 (protocol 3)
 * S -&gt; C   0x00 WELCOME  int protocol, int modKeys, boolean enabled
 *          0x01 SYNC     int count, count * { UTF key, UTF skill, double cooldownSeconds }
 *          0x02 COOLDOWN UTF skill, double remainingSeconds
 *          0x03 WHEEL    UTF wheelId, int count, int selectedIndex,   (protocol 2)
 *                        count * { UTF spellId, UTF display, UTF iconMaterial,
 *                                  int argb, double castSeconds,
 *                                  double cooldownSeconds, double mana }
 *          0x04 SELECTED UTF spellId                                  (protocol 2)
 *          0x05 ACCESSORY int slots, int usable, int count,           (protocol 3)
 *                        count * { int index, UTF material, int customModelData,
 *                                  UTF display, int amount, boolean active }
 *          0x06 STATS    int count, count * { UTF label, UTF value }   (protocol 4)
 *          0x07 EFFECTS  int count,                                     (protocol 5)
 *                        count * { UTF id, int level, int remainingMillis,
 *                                  int totalMillis, boolean beneficial }
 * </pre>
 *
 * <p>EFFECTS carries <b>how long is left and how long it ran for</b>, not a fraction,
 * so the wedge can be counted down on the client and the plugin can stay quiet while
 * nothing changes. The list arrives <b>already in the order it should be drawn</b>
 * (buffs first, then debuffs, each in the order they landed): the same order the
 * plugin's own BetterHud row uses, so the two paths cannot disagree about it.
 * <b>An empty list is legal</b> and means "nothing on you" -- it is the only way the
 * last effect ending gets announced.
 *
 * <p>ACCESSORY_CLICK is the one packet we send that can move an item, and it
 * carries no item: just which slot was clicked and with which button. The plugin
 * does the move (it has the cursor from {@code InventoryView#getCursor}) and
 * answers with a fresh 0x05 whether it accepted or refused, so the panel is drawn
 * from what came back rather than from what we hoped would happen.
 *
 * <p>STATS is display only: {@code label} and {@code value} are finished strings
 * (colour codes included) and <b>nothing is parsed out of them</b>. Which rows
 * exist is the plugin's decision, so a new stat needs no mod release.
 *
 * <p>The plugin remembers the protocol each player announced in HELLO and never
 * sends anything above it: protocol 1 gets no 0x03/0x04, protocol 2 gets no 0x05,
 * protocol 3 gets no 0x06. So {@link #PROTOCOL} and the version in HELLO have to
 * move together -- a mod that still says 3 simply never receives a stats packet.
 *
 * <p>Unknown packet ids are dropped in silence: the plugin may be newer than
 * this mod, and that must not throw.
 *
 * <p>Strings are {@link DataOutputStream#writeUTF} (2-byte length + modified UTF-8),
 * <b>not</b> {@code FriendlyByteBuf#writeUtf} (VarInt length). That is why the
 * payload is carried as raw bytes and encoded/decoded by hand here.
 *
 * <p>The 12 key mappings are <b>unbound by default</b> so they can never collide
 * with vanilla controls. The vanilla Controls screen is the key config; there is
 * no custom screen. If the plugin is absent, {@code canSend} is false for the
 * channel and every press is a no-op.
 *
 * <p>The received table feeds {@link SkillHud}, which lists the bound keys and counts
 * the cooldowns down. It is a read-only view of what arrived here: the HUD sends
 * nothing and is drawn only once a SYNC has come in, so a server without the plugin
 * still looks exactly like it does without the mod.
 */
public final class SkillKeyClient {
	private SkillKeyClient() {
	}

	private static final Logger LOGGER = LoggerFactory.getLogger("mmocreative/skillkeys");

	/**
	 * Protocol version we speak. Must match {@code ModChannel.PROTOCOL}.
	 *
	 * <p>2 adds the spell wheel (WHEEL / SELECT / SELECTED), 3 the accessory slots
	 * (ACCESSORY), 4 the stats block (STATS). The plugin gates the new packets on
	 * the version we send in HELLO, so a mod that still says 1 never receives a
	 * wheel, one that still says 2 never receives an accessory packet, and one that
	 * still says 3 never receives a stats packet.
	 */
	public static final int PROTOCOL = 5;

	/** How many MOD_n slots the plugin defines ({@code BindKey.MOD_KEYS}). */
	public static final int MOD_KEYS = 12;

	// client -> server
	private static final byte OUT_HELLO = 0x00;
	private static final byte OUT_KEY = 0x01;
	private static final byte OUT_RESYNC = 0x02;
	private static final byte OUT_SELECT = 0x03;
	private static final byte OUT_ACCESSORY_CLICK = 0x04;

	// server -> client
	private static final byte IN_WELCOME = 0x00;
	private static final byte IN_SYNC = 0x01;
	private static final byte IN_COOLDOWN = 0x02;
	private static final byte IN_WHEEL = 0x03;
	private static final byte IN_SELECTED = 0x04;
	private static final byte IN_ACCESSORY = 0x05;
	private static final byte IN_STATS = 0x06;
	/** The status effects on you, drawn by {@link EffectHud} (protocol 5). */
	private static final byte IN_EFFECTS = 0x07;

	/** Sanity cap on WHEEL, so a malformed length cannot make us allocate wildly. */
	private static final int MAX_WHEEL_SPELLS = 64;

	/**
	 * Same for ACCESSORY. The plugin's {@code AccessorySlots.HARD_MAX} is 9; this is
	 * loose enough that raising it there does not need a mod release, and tight
	 * enough that a garbled length cannot turn into a huge allocation.
	 */
	private static final int MAX_ACCESSORY_SLOTS = 64;

	/**
	 * Same for STATS. The rows are the plugin's to choose, so this is only a guard
	 * against a garbled length turning into a huge allocation; anything near it
	 * would not fit on the screen anyway.
	 */
	/** Upper bound on 0x07 rows. The plugin's own row has eighteen slots. */
	private static final int MAX_EFFECTS = 64;

	private static final int MAX_STATS_ROWS = 64;

	private static final String CATEGORY = "key.categories.mmocreative.skills";

	private static final KeyMapping[] KEYS = new KeyMapping[MOD_KEYS];

	/** Last SYNC we received: {@code MOD_n} -> skill + cooldown. */
	private static final Map<String, Binding> BINDINGS = new LinkedHashMap<>();

	/**
	 * True once a SYNC has arrived. <b>Not the same as "the map is non-empty"</b>:
	 * a player with nothing bound gets a SYNC with zero rows, and that is exactly the
	 * case where pressing a key has to be explained rather than ignored. Before the
	 * first SYNC we do not know anything and say nothing.
	 */
	private static boolean syncReceived;

	/**
	 * Skill id -&gt; {@link System#currentTimeMillis} when its cooldown ends, seeded from
	 * COOLDOWN packets and counted down locally.
	 *
	 * <p>This is the only cooldown the protocol gives us: COOLDOWN arrives once, right
	 * after a cast, with the remaining seconds. Nothing refreshes it, so the countdown
	 * here is an estimate that self-corrects on the next cast.
	 */
	private static final Map<String, Long> COOLDOWN_UNTIL = new HashMap<>();

	/** Whether the plugin said skills are active in this world (WELCOME). */
	private static boolean enabled;

	/** WELCOME with a protocol we do not know: warn once per session, not per join. */
	private static boolean warnedProtocol;

	/** HELLO already sent for this connection. */
	private static boolean helloSent;

	/**
	 * Ticks left to keep retrying HELLO. The server announces its plugin-message
	 * channels with {@code minecraft:register}, and that packet is <b>not ordered
	 * against</b> the JOIN event, so {@code canSend} can still be false when we
	 * join and become true a moment later. Retry for a few seconds instead of
	 * losing the handshake to a race.
	 */
	private static int helloRetriesLeft;

	/** ~10 seconds at 20 tps. Long enough for a slow login, short enough to stop. */
	private static final int HELLO_RETRY_TICKS = 200;

	/** One row of the SYNC table. */
	public record Binding(String skill, double cooldownSeconds) {
	}

	/** Read-only view of the current bindings (empty when the plugin is absent). */
	public static Map<String, Binding> bindings() {
		return java.util.Collections.unmodifiableMap(BINDINGS);
	}

	/** Whether the server told us the skill system applies here. */
	public static boolean enabled() {
		return enabled;
	}

	/** Whether a SYNC has ever arrived, i.e. whether the plugin is talking to us. */
	public static boolean syncReceived() {
		return syncReceived;
	}

	/** The {@link KeyMapping} for {@code MOD_n} ({@code n} is 1-based), for the HUD. */
	public static KeyMapping keyMapping(int number) {
		return number >= 1 && number <= MOD_KEYS ? KEYS[number - 1] : null;
	}

	/**
	 * Seconds left on {@code skill}'s cooldown, or 0.
	 *
	 * <p>Counted down from the last COOLDOWN packet; see {@link #COOLDOWN_UNTIL} for
	 * why this is an estimate rather than the server's own number.
	 */
	public static double cooldownLeft(String skill) {
		Long until = COOLDOWN_UNTIL.get(skill);
		if (until == null) {
			return 0;
		}
		double left = (until - System.currentTimeMillis()) / 1000.0;
		return left > 0 ? left : 0;
	}

	public static void register() {
		// Same payload type on both registries: the channel is bidirectional and
		// the body is raw bytes in either direction.
		PayloadTypeRegistry.playC2S().register(
				MmoCreativePayloads.SkillKeys.TYPE, MmoCreativePayloads.SkillKeys.CODEC);
		PayloadTypeRegistry.playS2C().register(
				MmoCreativePayloads.SkillKeys.TYPE, MmoCreativePayloads.SkillKeys.CODEC);

		registerKeys();
		registerReceiver();
		registerJoin();
		// The spell wheel rides the same channel; it owns its own key binding.
		SpellWheel.register();
		// So do the accessory slots, which own their inventory-screen hooks.
		AccessoryPanel.register();
		// The binding list HUD reads the table above; it sends nothing of its own.
		SkillHud.register();
		EffectHud.register();
	}

	private static void registerKeys() {
		for (int i = 0; i < MOD_KEYS; i++) {
			KEYS[i] = KeyBindingHelper.registerKeyBinding(new KeyMapping(
					"key.mmocreative.skill_" + (i + 1),
					InputConstants.Type.KEYSYM,
					InputConstants.UNKNOWN.getValue(),
					CATEGORY));
		}

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			tryHello();
			for (int i = 0; i < MOD_KEYS; i++) {
				boolean pressed = false;
				// Drain the click queue even when we cannot send, otherwise the
				// presses pile up and all fire at once the moment we can.
				while (KEYS[i].consumeClick()) {
					pressed = true;
				}
				if (pressed) {
					sendKey(i + 1);
				}
			}
		});
	}

	private static void registerJoin() {
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
			BINDINGS.clear();
			syncReceived = false;
			COOLDOWN_UNTIL.clear();
			enabled = false;
			SpellWheel.reset();
			AccessoryPanel.reset();
			SkillHud.reset();
			EffectHud.reset();
			helloSent = false;
			helloRetriesLeft = HELLO_RETRY_TICKS;
			tryHello();
		});
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			helloSent = false;
			helloRetriesLeft = 0;
			BINDINGS.clear();
			syncReceived = false;
			COOLDOWN_UNTIL.clear();
			enabled = false;
			SpellWheel.reset();
			AccessoryPanel.reset();
			SkillHud.reset();
			EffectHud.reset();
		});
	}

	/** Send HELLO as soon as the channel is available. No-op once sent or given up. */
	private static void tryHello() {
		if (helloSent || helloRetriesLeft <= 0) {
			return;
		}
		helloRetriesLeft--;
		if (!canSend()) {
			return; // plugin absent (or the register packet has not landed yet)
		}
		helloSent = true;
		send(out -> {
			out.writeByte(OUT_HELLO);
			out.writeInt(PROTOCOL);
			out.writeUTF(modVersion());
		});
		LOGGER.debug("mcrpg:keys HELLO sent (protocol {}, mod {})", PROTOCOL, modVersion());
	}

	private static boolean canSend() {
		return ClientPlayNetworking.canSend(MmoCreativePayloads.SkillKeys.TYPE);
	}

	/** Version string from the mod metadata, so the plugin log shows the real build. */
	private static String modVersion() {
		return FabricLoader.getInstance()
				.getModContainer(MmoCreativeClient.MOD_ID)
				.map(container -> container.getMetadata().getVersion().getFriendlyString())
				.orElse("unknown");
	}

	/**
	 * A skill key was pressed. Sends it, and <b>tells the player when nothing will
	 * happen</b>: an unbound key and a world where skills are off are both silent
	 * server-side, which used to look exactly like a broken mod.
	 *
	 * <p>Nothing is said before the first SYNC, and nothing at all on a server without
	 * the plugin ({@code canSend} false) -- there the press has to stay a no-op.
	 */
	private static void sendKey(int number) {
		if (!canSend()) {
			return;
		}
		String name = "MOD_" + number;
		send(out -> {
			out.writeByte(OUT_KEY);
			out.writeUTF(name);
		});
		if (!syncReceived) {
			return; // we do not know the table yet; do not guess out loud
		}
		if (!enabled) {
			Feedback.actionBar(Component.translatable("msg.mmocreative.skill.disabled")
					.withStyle(ChatFormatting.GRAY));
			return;
		}
		Binding binding = BINDINGS.get(name);
		if (binding == null) {
			Feedback.actionBar(Component.translatable("msg.mmocreative.skill.unbound", name, name)
					.withStyle(ChatFormatting.GRAY));
			return;
		}
		// Bound: show the list for a few seconds instead of a message, so the player
		// sees the cooldown they just started rather than a line of text.
		SkillHud.flash();
	}

	/** Tell the plugin which spell the wheel was released on. */
	static void sendSelect(String spellId) {
		if (!canSend()) {
			return;
		}
		send(out -> {
			out.writeByte(OUT_SELECT);
			out.writeUTF(spellId);
		});
		LOGGER.debug("mcrpg:keys SELECT {}", spellId);
	}

	/**
	 * Report a click on an accessory slot. <b>Nothing else happens here:</b> the move
	 * is the plugin's, and the panel redraws when the 0x05 it sends back arrives.
	 *
	 * @param index  slot position, as it came in ACCESSORY
	 * @param button 0 = left, 1 = right, 2 = shift + left
	 */
	static void sendAccessoryClick(int index, int button) {
		if (!canSend()) {
			return;
		}
		send(out -> {
			out.writeByte(OUT_ACCESSORY_CLICK);
			out.writeInt(index);
			out.writeInt(button);
		});
		LOGGER.debug("mcrpg:keys ACCESSORY_CLICK index={} button={}", index, button);
	}

	/** Ask the plugin to resend the binding table. Not bound to anything by default. */
	public static void requestResync() {
		if (!canSend()) {
			return;
		}
		send(out -> out.writeByte(OUT_RESYNC));
	}

	// ------------------------------------------------------------ receive

	private static void registerReceiver() {
		ClientPlayNetworking.registerGlobalReceiver(
				MmoCreativePayloads.SkillKeys.TYPE,
				(payload, context) -> context.client().execute(() -> handle(payload.data())));
	}

	private static void handle(byte[] data) {
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
			switch (in.readByte()) {
				case IN_WELCOME -> welcome(in.readInt(), in.readInt(), in.readBoolean());
				case IN_SYNC -> sync(in);
				case IN_COOLDOWN -> cooldown(in.readUTF(), in.readDouble());
				case IN_WHEEL -> wheel(in);
				case IN_SELECTED -> SpellWheel.applySelected(in.readUTF());
				case IN_ACCESSORY -> accessory(in);
				case IN_STATS -> stats(in);
				case IN_EFFECTS -> effects(in);
				default -> LOGGER.debug("unknown mcrpg:keys packet ({} bytes)", data.length);
			}
		} catch (IOException e) {
			LOGGER.debug("malformed mcrpg:keys packet: {}", e.toString());
		}
	}

	private static void welcome(int protocol, int modKeys, boolean worldEnabled) {
		enabled = worldEnabled;
		if (protocol != PROTOCOL && !warnedProtocol) {
			warnedProtocol = true;
			if (protocol < PROTOCOL) {
				// The usual case right after a mod release: the plugin is behind, so it
				// simply never sends the packets it does not know about (it gates them
				// on the version we announced in HELLO). Everything older still works.
				LOGGER.info("mcrpg:keys: the plugin speaks protocol {} and this mod {}."
						+ " The newer packets will not arrive; nothing else changes.", protocol, PROTOCOL);
			} else {
				LOGGER.warn("mcrpg:keys protocol mismatch: server speaks {}, this mod speaks {}."
						+ " Skill keys may not work; update the mod or the plugin.", protocol, PROTOCOL);
				// This is the half the player can act on, and the log is not where they
				// would look: the plugin is ahead, so features simply will not appear.
				Feedback.chat(Component.translatable("msg.mmocreative.protocol.outdated")
						.withStyle(ChatFormatting.YELLOW));
			}
		}
		LOGGER.debug("mcrpg:keys WELCOME protocol={} modKeys={} enabled={}", protocol, modKeys, worldEnabled);
		if (modKeys > MOD_KEYS) {
			LOGGER.debug("server offers {} MOD slots but this mod only has {}", modKeys, MOD_KEYS);
		}
	}

	private static void sync(DataInputStream in) throws IOException {
		int count = in.readInt();
		BINDINGS.clear();
		for (int i = 0; i < count; i++) {
			String key = in.readUTF();
			String skill = in.readUTF();
			double cooldown = in.readDouble();
			BINDINGS.put(key, new Binding(skill, cooldown));
		}
		syncReceived = true;
		// The table just changed (login, /mcrpg bind, reload). Show it briefly so the
		// player can see what the keys do without having to pin the HUD first.
		SkillHud.flash();
		LOGGER.debug("mcrpg:keys SYNC {} binding(s): {}", count, BINDINGS);
	}

	/**
	 * WHEEL. Parsed into memory first and only then applied, so a truncated
	 * packet leaves the previous wheel alone instead of half-replacing it.
	 */
	private static void wheel(DataInputStream in) throws IOException {
		String wheelId = in.readUTF();
		int count = in.readInt();
		int selectedIndex = in.readInt();
		if (count < 0 || count > MAX_WHEEL_SPELLS) {
			LOGGER.debug("mcrpg:keys WHEEL with an implausible count {}; ignored", count);
			return;
		}
		List<SpellWheel.Spell> spells = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			spells.add(new SpellWheel.Spell(
					in.readUTF(),      // spellId
					in.readUTF(),      // display
					in.readUTF(),      // iconMaterial
					in.readInt(),      // argb
					in.readDouble(),   // castSeconds
					in.readDouble(),   // cooldownSeconds
					in.readDouble())); // mana
		}
		SpellWheel.applyWheel(wheelId, selectedIndex, spells);
	}

	/**
	 * ACCESSORY. Parsed whole before it is applied, for the same reason as
	 * {@link #wheel}: a truncated packet must leave the last good panel alone
	 * rather than half-replace it.
	 *
	 * <p><b>Only the occupied slots are on the wire</b> ({@code count} counts those,
	 * not {@code slots}), which is why every entry carries its own {@code index}.
	 */
	private static void accessory(DataInputStream in) throws IOException {
		int slots = in.readInt();
		int usable = in.readInt();
		int count = in.readInt();
		if (slots < 0 || slots > MAX_ACCESSORY_SLOTS || count < 0 || count > slots) {
			LOGGER.debug("mcrpg:keys ACCESSORY with implausible slots={} count={}; ignored", slots, count);
			return;
		}
		List<AccessoryPanel.Slot> entries = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			entries.add(new AccessoryPanel.Slot(
					in.readInt(),      // index
					in.readUTF(),      // material (Bukkit Material name)
					in.readInt(),      // customModelData, 0 = none
					in.readUTF(),      // display, still carrying its & colour codes
					in.readInt(),      // amount
					in.readBoolean()));// active
		}
		AccessoryPanel.apply(slots, usable, entries);
	}

	/**
	 * STATS. Parsed whole before it is applied, like {@link #wheel} and
	 * {@link #accessory}.
	 *
	 * <p><b>Nothing here looks at what the rows mean.</b> Both strings are for
	 * display, colour codes and all, and the order is the plugin's. {@code count = 0}
	 * is legal and means "no rows", which takes the block off the screen.
	 */
	private static void stats(DataInputStream in) throws IOException {
		int count = in.readInt();
		if (count < 0 || count > MAX_STATS_ROWS) {
			LOGGER.debug("mcrpg:keys STATS with an implausible count {}; ignored", count);
			return;
		}
		List<AccessoryPanel.Stat> rows = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			rows.add(new AccessoryPanel.Stat(
					in.readUTF(),   // label, with its & colour codes
					in.readUTF())); // value, likewise
		}
		AccessoryPanel.applyStats(rows);
	}

	/**
	 * EFFECTS. Straight into {@link EffectHud}; nothing here decides anything.
	 *
	 * <p>The count is bounded for the same reason every other list is: a malformed or
	 * hostile packet must not be able to make us allocate without limit.
	 */
	private static void effects(DataInputStream in) throws IOException {
		int count = in.readInt();
		if (count < 0 || count > MAX_EFFECTS) {
			LOGGER.debug("mcrpg:keys EFFECTS with an implausible count {}; ignored", count);
			return;
		}
		long now = System.currentTimeMillis();
		List<EffectHud.Effect> list = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			String id = in.readUTF();
			int level = in.readInt();
			int remaining = in.readInt();
			int total = in.readInt();
			boolean beneficial = in.readBoolean();
			list.add(new EffectHud.Effect(id, level, now + Math.max(0, remaining),
					Math.max(0, total), beneficial));
		}
		EffectHud.apply(list);
	}

	/**
	 * COOLDOWN. Kept so the HUD can count it down; the protocol never sends an update,
	 * so this is a local estimate that the next cast corrects.
	 */
	private static void cooldown(String skill, double remainingSeconds) {
		if (remainingSeconds > 0) {
			COOLDOWN_UNTIL.put(skill, System.currentTimeMillis() + (long) (remainingSeconds * 1000));
		} else {
			COOLDOWN_UNTIL.remove(skill);
		}
		SkillHud.flash();
		LOGGER.debug("mcrpg:keys COOLDOWN {} {}s", skill, remainingSeconds);
	}

	// ------------------------------------------------------------ encoding

	private interface Body {
		void write(DataOutputStream out) throws IOException;
	}

	private static void send(Body body) {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(bytes)) {
			body.write(out);
		} catch (IOException e) {
			LOGGER.debug("could not build mcrpg:keys packet: {}", e.toString());
			return;
		}
		ClientPlayNetworking.send(new MmoCreativePayloads.SkillKeys(bytes.toByteArray()));
	}
}

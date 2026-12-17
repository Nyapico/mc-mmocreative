package com.mmocreative.client;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Wire payloads for the three {@code mmocreative} channels. See
 * {@code /opt/mmocreative/docs/protocol.md}. All payloads are treated as raw
 * bytes: we never lean on {@code RegistryFriendlyByteBuf}'s ItemStack stream
 * codec, so the encoding stays stable across NMS versions (protocol requirement).
 */
public final class MmoCreativePayloads {
	private MmoCreativePayloads() {
	}

	/**
	 * {@code mmocreative:hello} (C -> S). Sent once right after joining a world.
	 * Payload is a single VarInt = protocol version (1).
	 */
	public record Hello(int version) implements CustomPacketPayload {
		public static final Type<Hello> TYPE =
				new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("mmocreative", "hello"));

		// Encoder is (value, buf); decoder is (buf) -> value.
		public static final StreamCodec<FriendlyByteBuf, Hello> CODEC =
				CustomPacketPayload.codec(
						(value, buf) -> buf.writeVarInt(value.version()),
						buf -> new Hello(buf.readVarInt()));

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	/**
	 * {@code mmocreative:refresh} (C -> S). Manual re-fetch request. No payload body.
	 */
	public record Refresh() implements CustomPacketPayload {
		public static final Type<Refresh> TYPE =
				new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("mmocreative", "refresh"));

		public static final StreamCodec<FriendlyByteBuf, Refresh> CODEC =
				CustomPacketPayload.codec(
						(value, buf) -> {
						},
						buf -> new Refresh());

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	/**
	 * {@code mmocreative:catalog} (S -> C). Item catalog, possibly split across
	 * several packets. We carry the whole chunk as raw bytes and hand-parse it in
	 * {@link Catalog}; that keeps the on-wire format identical to the plugin's
	 * hand-written FriendlyByteBuf.
	 */
	public record Catalog(byte[] data) implements CustomPacketPayload {
		public static final Type<Catalog> TYPE =
				new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("mmocreative", "catalog"));

		public static final StreamCodec<FriendlyByteBuf, Catalog> CODEC =
				CustomPacketPayload.codec(
						(value, buf) -> buf.writeBytes(value.data()),
						buf -> {
							byte[] bytes = new byte[buf.readableBytes()];
							buf.readBytes(bytes);
							return new Catalog(bytes);
						});

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}

	/**
	 * {@code mcrpg:keys} (both directions). The SRPG plugin's skill-key channel;
	 * the wire format is {@link java.io.DataOutputStream}-shaped (so strings are
	 * {@code writeUTF}, <b>not</b> {@code FriendlyByteBuf#writeUtf}), which is why
	 * this payload is raw bytes and the bodies are built/parsed in
	 * {@link SkillKeyClient}. Source of truth for the protocol is the plugin's
	 * {@code dev.shiba.mcrpg.bind.ModChannel} javadoc.
	 */
	public record SkillKeys(byte[] data) implements CustomPacketPayload {
		public static final Type<SkillKeys> TYPE =
				new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("mcrpg", "keys"));

		public static final StreamCodec<FriendlyByteBuf, SkillKeys> CODEC =
				CustomPacketPayload.codec(
						(value, buf) -> buf.writeBytes(value.data()),
						buf -> {
							byte[] bytes = new byte[buf.readableBytes()];
							buf.readBytes(bytes);
							return new SkillKeys(bytes);
						});

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}
}

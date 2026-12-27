/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.util.ForbricLog;

/**
 * Drops fabric-networking-api-v1's packet-codec wrappers where the merged base already carries their effect.
 *
 * <p>Fabric installs its custom-payload type provider from {@code CustomPayloadC2SPacketMixin} and
 * {@code CustomPayloadS2CPacketMixin}, whose {@code @WrapOperation}s target the two-argument
 * {@code CustomPacketPayload.codec(FallbackProvider, List)}. The merged base calls NeoForge's four-argument
 * overload instead, so the three wrappers never attach. The kernel already provides the same provider afterwards
 * through {@code KernelFabricPayloads.install} at each four-argument call in the packet {@code <clinit>s}, and
 * {@code CustomPayloadPacketCodecMixin.wrapGetCodec} is likewise superseded by
 * {@code PayloadInterop.findCodec} in the merged twin {@code CustomPacketPayload$1$forbricneo}. The wrappers are
 * therefore dead on this base: leaving them in place only produces per-handler "did not attach" warnings and keeps
 * the mod listed as partially applied.
 *
 * <p>The adapter only removes the measured handlers (and the private lambdas they own). It requires the merged
 * hosts to prove that the replacement is present: the two packet classes must call the four-argument codec, and the
 * {@code $forbricneo} twin must route {@code findCodec} through {@code PayloadInterop.findCodec}. Every other shape,
 * and {@code -Dforbric.fabricNetworking=off}, leaves the mixin untouched. The codec mixin's provider field and
 * {@code fabric_setPacketCodecProvider} setter are kept, because {@code KernelFabricPayloads.install} calls them.
 */
public final class FabricNetworkingMixinAdapter {
	/** {@code off} leaves the mixins in place. */
	public static final String PROPERTY = "forbric.fabricNetworking";

	static final String C2S_MIXIN = "net/fabricmc/fabric/mixin/networking/CustomPayloadC2SPacketMixin";
	static final String S2C_MIXIN = "net/fabricmc/fabric/mixin/networking/CustomPayloadS2CPacketMixin";
	static final String CODEC_MIXIN = "net/fabricmc/fabric/mixin/networking/CustomPayloadPacketCodecMixin";

	static final String C2S_HOST = "net/minecraft/network/protocol/common/ServerboundCustomPayloadPacket";
	static final String S2C_HOST = "net/minecraft/network/protocol/common/ClientboundCustomPayloadPacket";
	static final String CODEC_HOST = "net/minecraft/network/protocol/common/custom/CustomPacketPayload$1";
	static final String CODEC_TWIN = CODEC_HOST + MixinMergedTwin.NEO_SUFFIX;

	static final String PACKET_CODEC = "net/minecraft/network/protocol/common/custom/CustomPacketPayload";
	static final String PACKET_CODEC_FOUR_ARG =
			"(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;"
			+ "Lnet/minecraft/network/ConnectionProtocol;Lnet/minecraft/network/protocol/PacketFlow;)"
			+ "Lnet/minecraft/network/codec/StreamCodec;";
	static final String PACKET_CODEC_TWO_ARG =
			"(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;)"
			+ "Lnet/minecraft/network/codec/StreamCodec;";
	static final String CODEC_HELPER = "net/forbric/kernel/runtime/KernelFabricPayloads";
	static final String FIND_CODEC_HELPER = "net/forbric/kernel/interop/PayloadInterop";
	static final String FIND_CODEC_DESC = "(Ljava/util/Map;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
			+ "Ljava/lang/Object;)Ljava/lang/Object;";
	static final String FIND_CODEC_SELF = "(Lnet/minecraft/resources/ResourceLocation;)"
			+ "Lnet/minecraft/network/codec/StreamCodec;";

	static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	static final String STREAM_CODEC = "Lnet/minecraft/network/codec/StreamCodec;";
	static final String TYPE_AND_CODEC =
			"Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$TypeAndCodec;";
	static final String WRAP_DESC = "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;"
			+ "Ljava/util/List;" + OPERATION + ")" + STREAM_CODEC;
	static final String WRAP_GET_DESC = "(" + STREAM_CODEC + "Lnet/minecraft/resources/ResourceLocation;" + OPERATION
			+ "Lnet/minecraft/network/FriendlyByteBuf;)" + STREAM_CODEC;
	static final String C2S_LAMBDA = "lambda$wrapCodec$0(Lnet/minecraft/network/FriendlyByteBuf;"
			+ "Lnet/minecraft/resources/ResourceLocation;)" + TYPE_AND_CODEC;
	static final String S2C_PLAY_LAMBDA = "lambda$wrapPlayCodec$0(Lnet/minecraft/network/RegistryFriendlyByteBuf;"
			+ "Lnet/minecraft/resources/ResourceLocation;)" + TYPE_AND_CODEC;
	static final String S2C_CONFIG_LAMBDA = "lambda$wrapConfigCodec$1(Lnet/minecraft/network/FriendlyByteBuf;"
			+ "Lnet/minecraft/resources/ResourceLocation;)" + TYPE_AND_CODEC;

	private FabricNetworkingMixinAdapter() {
	}

	/** Whether this is one of the three networking payload-codec mixins this adapter knows. */
	static boolean matches(ClassNode mixin) {
		return mixin != null && (C2S_MIXIN.equals(mixin.name) || S2C_MIXIN.equals(mixin.name)
				|| CODEC_MIXIN.equals(mixin.name));
	}

	/** @return how many dead handlers were dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		return adapt(mixin, targets, true);
	}

	/** Discovery-time calls pass {@code announce=false} so a drop is logged once. */
	static int adapt(ClassNode mixin, Function<String, ClassNode> targets, boolean announce) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.methods == null || targets == null) return 0;
		if (C2S_MIXIN.equals(mixin.name)) return adaptPackets(mixin, targets, C2S_HOST,
				List.of("wrapCodec"), List.of(C2S_LAMBDA), 1, announce);
		if (S2C_MIXIN.equals(mixin.name)) return adaptPackets(mixin, targets, S2C_HOST,
				List.of("wrapPlayCodec", "wrapConfigCodec"), List.of(S2C_PLAY_LAMBDA, S2C_CONFIG_LAMBDA), 2,
				announce);
		if (CODEC_MIXIN.equals(mixin.name)) return adaptCodec(mixin, targets, announce);
		return 0;
	}

	private static int adaptPackets(ClassNode mixin, Function<String, ClassNode> targets, String hostName,
			List<String> handlerNames, List<String> lambdaNames, int expectedHandlers, boolean announce) {
		ClassNode host = targets.apply(hostName);
		if (host == null || host.methods == null) return 0;
		MethodNode clinit = method(host, "<clinit>", "()V");
		if (clinit == null) return 0;
		int fourArg = 0;
		int twoArg = 0;
		for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (!PACKET_CODEC.equals(call.owner) || !"codec".equals(call.name)) continue;
			if (PACKET_CODEC_FOUR_ARG.equals(call.desc)) fourArg++;
			if (PACKET_CODEC_TWO_ARG.equals(call.desc)) twoArg++;
		}
		if (fourArg == 0 || twoArg != 0) return 0;
		if (mixin.fields != null && !mixin.fields.isEmpty()) return 0;

		int injectors = 0;
		for (MethodNode m : mixin.methods) injectors += injectorAnnotations(m);
		if (injectors != expectedHandlers) return 0;
		for (String name : handlerNames) {
			MethodNode handler = method(mixin, name, WRAP_DESC);
			if (handler == null) return 0;
			if (uniqueAnnotation(handler, WRAP_OPERATION) == null) return 0;
			if (!hasCall(handler, "com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call")
					|| !hasCall(handler, null, "fabric_setPacketCodecProvider")) {
				return 0;
			}
			if (calledElsewhere(mixin, handler)) return 0;
		}
		for (String lambda : lambdaNames) {
			int paren = lambda.indexOf('(');
			MethodNode m = method(mixin, lambda.substring(0, paren), lambda.substring(paren));
			if (m == null) return 0;
		}
		int expectedMethods = 1 + handlerNames.size() + lambdaNames.size();
		if (mixin.methods.size() != expectedMethods) return 0;

		int dropped = 0;
		for (String name : handlerNames) dropped += mixin.methods.removeIf(m -> name.equals(m.name) && WRAP_DESC.equals(m.desc)) ? 1 : 0;
		for (String lambda : lambdaNames) {
			int paren = lambda.indexOf('(');
			String name = lambda.substring(0, paren);
			String desc = lambda.substring(paren);
			dropped += mixin.methods.removeIf(m -> name.equals(m.name) && desc.equals(m.desc)) ? 1 : 0;
		}
		if (dropped != handlerNames.size() + lambdaNames.size()) return 0;
		if (announce) {
			ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.') + ": dropped " + handlerNames
					+ " - merged " + hostName.replace('/', '.') + " calls NeoForge's four-argument "
					+ "CustomPacketPayload.codec, so these two-argument wrappers have no anchor; "
					+ "KernelFabricPayloads.install already sets the Fabric payload provider on the codec");
		}
		return handlerNames.size();
	}

	private static int adaptCodec(ClassNode mixin, Function<String, ClassNode> targets, boolean announce) {
		ClassNode twin = targets.apply(CODEC_TWIN);
		if (twin == null || twin.methods == null) return 0;
		MethodNode find = method(twin, "findCodec", FIND_CODEC_SELF);
		if (find == null || !hasStaticCall(find, FIND_CODEC_HELPER, "findCodec", FIND_CODEC_DESC)) return 0;
		if (mixin.fields == null || mixin.fields.size() != 1) return 0;

		int injectors = 0;
		for (MethodNode m : mixin.methods) injectors += injectorAnnotations(m);
		if (injectors != 1) return 0;
		MethodNode handler = method(mixin, "wrapGetCodec", WRAP_GET_DESC);
		if (handler == null) return 0;
		AnnotationNode annotation = uniqueAnnotation(handler, WRAP_OPERATION);
		if (annotation == null) return 0;
		List<String> selectors = MixinFit.stringList(MixinFit.value(annotation, "method"));
		boolean writeCap = false;
		boolean decode = false;
		for (String selector : selectors) {
			if (selector.startsWith("writeCap(")) writeCap = true;
			if (selector.startsWith("decode(")) decode = true;
		}
		if (!writeCap || !decode) return 0;
		if (method(mixin, "fabric_setPacketCodecProvider",
				"(Lnet/fabricmc/fabric/impl/networking/CustomPayloadTypeProvider;)V") == null) {
			return 0;
		}
		if (!hasCall(handler, "com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call")) return 0;
		if (calledElsewhere(mixin, handler)) return 0;

		mixin.methods.remove(handler);
		if (announce) {
			ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.') + ": dropped wrapGetCodec - merged "
					+ "CustomPacketPayload$1$forbricneo routes findCodec through PayloadInterop.findCodec, which "
					+ "already asks Fabric's payload registry; the provider field and setter stay for "
					+ "KernelFabricPayloads.install");
		}
		return 1;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode m : owner.methods) if (name.equals(m.name) && desc.equals(m.desc)) return m;
		return null;
	}

	private static int injectorAnnotations(MethodNode m) {
		int count = 0;
		count += countInjectorPrefix(m.visibleAnnotations);
		count += countInjectorPrefix(m.invisibleAnnotations);
		return count;
	}

	private static int countInjectorPrefix(List<AnnotationNode> annotations) {
		if (annotations == null) return 0;
		int count = 0;
		for (AnnotationNode a : annotations) {
			if (a.desc != null && (a.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")
					|| a.desc.startsWith("Lcom/llamalad7/mixinextras/injector/"))) {
				count++;
			}
		}
		return count;
	}

	private static AnnotationNode uniqueAnnotation(MethodNode m, String desc) {
		AnnotationNode found = null;
		int count = 0;
		for (List<AnnotationNode> list : List.of(m.visibleAnnotations == null ? List.<AnnotationNode>of() : m.visibleAnnotations,
				m.invisibleAnnotations == null ? List.<AnnotationNode>of() : m.invisibleAnnotations)) {
			for (AnnotationNode a : list) {
				if (desc.equals(a.desc)) {
					found = a;
					count++;
				}
			}
		}
		return count == 1 ? found : null;
	}

	private static boolean hasCall(MethodNode m, String owner, String name) {
		for (AbstractInsnNode insn : m.instructions) {
			if (insn instanceof MethodInsnNode call && name.equals(call.name)
					&& (owner == null || owner.equals(call.owner))) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasStaticCall(MethodNode m, String owner, String name, String desc) {
		for (AbstractInsnNode insn : m.instructions) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					&& owner.equals(call.owner) && name.equals(call.name) && desc.equals(call.desc)) {
				return true;
			}
		}
		return false;
	}

	private static boolean calledElsewhere(ClassNode mixin, MethodNode handler) {
		for (MethodNode m : mixin.methods) {
			if (m == handler || m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof MethodInsnNode call && handler.name.equals(call.name)
						&& handler.desc.equals(call.desc)) {
					return true;
				}
			}
		}
		return false;
	}
}

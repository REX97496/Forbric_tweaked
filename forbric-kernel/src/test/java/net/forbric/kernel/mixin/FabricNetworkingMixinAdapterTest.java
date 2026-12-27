package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Exercises the Fabric networking payload-codec wrapper drop against synthetic merged-host shapes. */
@ResourceLock("system-properties")
class FabricNetworkingMixinAdapterTest {
	private static final String PACKET_CODEC = "net/minecraft/network/protocol/common/custom/CustomPacketPayload";
	private static final String FALLBACK =
			"Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;";
	private static final String LIST = "Ljava/util/List;";
	private static final String STREAM_CODEC = "Lnet/minecraft/network/codec/StreamCodec;";
	private static final String FOUR_ARG = "(" + FALLBACK + LIST
			+ "Lnet/minecraft/network/ConnectionProtocol;Lnet/minecraft/network/protocol/PacketFlow;)" + STREAM_CODEC;
	private static final String TWO_ARG = "(" + FALLBACK + LIST + ")" + STREAM_CODEC;
	private static final String WRAP = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String OPERATION =
			"Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	private static final String OPERATION_OWNER =
			"com/llamalad7/mixinextras/injector/wrapoperation/Operation";
	private static final String WRAP_DESC = "(" + FALLBACK + LIST + OPERATION + ")" + STREAM_CODEC;
	private static final String WRAP_GET_DESC = "(" + STREAM_CODEC + "Lnet/minecraft/resources/ResourceLocation;"
			+ OPERATION + "Lnet/minecraft/network/FriendlyByteBuf;)" + STREAM_CODEC;
	private static final String TYPE_AND_CODEC =
			"Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$TypeAndCodec;";

	@AfterEach void reset() { System.clearProperty(FabricNetworkingMixinAdapter.PROPERTY); }

	@Test void theOneTwentyOneServerboundMixinDropsTheWrapperAndItsLambda() {
		ClassNode mixin = packetMixin(FabricNetworkingMixinAdapter.C2S_MIXIN, "wrapCodec",
				FabricNetworkingMixinAdapter.C2S_LAMBDA);
		Map<String, ClassNode> hosts = new HashMap<>();
		hosts.put(FabricNetworkingMixinAdapter.C2S_HOST, packetHost());
		assertEquals(1, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
		assertNull(method(mixin, "wrapCodec"));
		assertNull(method(mixin, "lambda$wrapCodec$0"));
		assertNotNull(method(mixin, "<init>"));
		assertEquals(0, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
	}

	@Test void theOneTwentyOneClientboundMixinDropsBothWrappersAndBothLambdas() {
		ClassNode mixin = packetMixin(FabricNetworkingMixinAdapter.S2C_MIXIN, "wrapPlayCodec",
				FabricNetworkingMixinAdapter.S2C_PLAY_LAMBDA);
		addWrapper(mixin, "wrapConfigCodec", FabricNetworkingMixinAdapter.S2C_CONFIG_LAMBDA);
		Map<String, ClassNode> hosts = new HashMap<>();
		hosts.put(FabricNetworkingMixinAdapter.S2C_HOST, packetHost());
		assertEquals(2, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
		assertNull(method(mixin, "wrapPlayCodec"));
		assertNull(method(mixin, "wrapConfigCodec"));
		assertNull(method(mixin, "lambda$wrapPlayCodec$0"));
		assertNull(method(mixin, "lambda$wrapConfigCodec$1"));
		assertEquals(1, mixin.methods.size());
	}

	@Test void theCodecMixinDropsOnlyWrapGetCodecAndKeepsItsProvider() {
		ClassNode mixin = codecMixin();
		Map<String, ClassNode> hosts = new HashMap<>();
		hosts.put(FabricNetworkingMixinAdapter.CODEC_TWIN, codecTwin());
		assertEquals(1, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
		assertNull(method(mixin, "wrapGetCodec"));
		assertNotNull(method(mixin, "fabric_setPacketCodecProvider"));
		assertEquals(1, mixin.fields.size());
		assertEquals(0, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
	}

	@Test void aPacketHostWithoutTheFourArgumentCallOrStillCallingTwoArgumentIsRefused() {
		Map<String, ClassNode> hosts = new HashMap<>();
		ClassNode host = new ClassNode();
		host.name = FabricNetworkingMixinAdapter.C2S_HOST;
		ClassNode mixin = packetMixin(FabricNetworkingMixinAdapter.C2S_MIXIN, "wrapCodec",
				FabricNetworkingMixinAdapter.C2S_LAMBDA);
		hosts.put(FabricNetworkingMixinAdapter.C2S_HOST, host);
		assertEquals(0, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
		assertNotNull(method(mixin, "wrapCodec"));

		host = packetHost();
		clinit(host).instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, PACKET_CODEC, "codec",
				TWO_ARG, false));
		clinit(host).instructions.insert(new InsnNode(Opcodes.ACONST_NULL));
		hosts.put(FabricNetworkingMixinAdapter.C2S_HOST, host);
		assertEquals(0, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
	}

	@Test void aTwinThatDoesNotRouteFindCodecThroughPayloadInteropIsRefused() {
		ClassNode mixin = codecMixin();
		ClassNode twin = codecTwin();
		twin.methods.remove(method(twin, "findCodec"));
		MethodNode plain = new MethodNode(Opcodes.ACC_PRIVATE, "findCodec",
				"(Lnet/minecraft/resources/ResourceLocation;)" + STREAM_CODEC, null, null);
		plain.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		plain.instructions.add(new InsnNode(Opcodes.ARETURN));
		twin.methods.add(plain);
		Map<String, ClassNode> hosts = new HashMap<>();
		hosts.put(FabricNetworkingMixinAdapter.CODEC_TWIN, twin);
		assertEquals(0, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));
		assertNotNull(method(mixin, "wrapGetCodec"));
	}

	@Test void anExternalCallerAndThePropertyOffBothRefuse() {
		ClassNode mixin = packetMixin(FabricNetworkingMixinAdapter.C2S_MIXIN, "wrapCodec",
				FabricNetworkingMixinAdapter.C2S_LAMBDA);
		MethodNode init = method(mixin, "<init>");
		init.instructions.insert(new InsnNode(Opcodes.ACONST_NULL));
		init.instructions.insert(new InsnNode(Opcodes.ACONST_NULL));
		init.instructions.insert(new InsnNode(Opcodes.ACONST_NULL));
		init.instructions.insert(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, FabricNetworkingMixinAdapter.C2S_MIXIN,
				"wrapCodec", WRAP_DESC, false));
		Map<String, ClassNode> hosts = new HashMap<>();
		hosts.put(FabricNetworkingMixinAdapter.C2S_HOST, packetHost());
		assertEquals(0, FabricNetworkingMixinAdapter.adapt(mixin, hosts::get));

		System.setProperty(FabricNetworkingMixinAdapter.PROPERTY, "off");
		ClassNode untouched = packetMixin(FabricNetworkingMixinAdapter.C2S_MIXIN, "wrapCodec",
				FabricNetworkingMixinAdapter.C2S_LAMBDA);
		assertEquals(0, FabricNetworkingMixinAdapter.adapt(untouched, hosts::get));
		assertNotNull(method(untouched, "wrapCodec"));
	}

	private static ClassNode packetMixin(String name, String handlerName, String lambda) {
		ClassNode mixin = new ClassNode();
		mixin.name = name;
		mixin.methods.add(new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null));
		addWrapper(mixin, handlerName, lambda);
		return mixin;
	}

	private static void addWrapper(ClassNode mixin, String handlerName, String lambda) {
		int arg = lambda.indexOf('(');
		String lambdaName = lambda.substring(0, arg);
		String lambdaDesc = lambda.substring(arg);
		MethodNode lambdaNode = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, lambdaName, lambdaDesc,
				null, null);
		lambdaNode.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		lambdaNode.instructions.add(new InsnNode(Opcodes.ARETURN));
		mixin.methods.add(lambdaNode);

		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, handlerName, WRAP_DESC, null,
				null);
		handler.visibleAnnotations = new ArrayList<>(List.of(wrapOperation(
				List.of("codec(" + TWO_ARG + ")" + STREAM_CODEC))));
		handler.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		handler.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, OPERATION_OWNER, "call",
				"()Ljava/lang/Object;", true));
		handler.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, mixin.name,
				"fabric_setPacketCodecProvider",
				"(Lnet/fabricmc/fabric/impl/networking/CustomPayloadTypeProvider;)V", false));
		handler.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		handler.instructions.add(new InsnNode(Opcodes.ARETURN));
		mixin.methods.add(handler);
	}

	private static ClassNode packetHost() {
		ClassNode host = new ClassNode();
		host.name = FabricNetworkingMixinAdapter.C2S_HOST;
		MethodNode init = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		init.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		init.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		init.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		init.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		init.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PACKET_CODEC, "codec", FOUR_ARG, false));
		init.instructions.add(new InsnNode(Opcodes.POP));
		init.instructions.add(new InsnNode(Opcodes.RETURN));
		host.methods.add(init);
		return host;
	}

	private static MethodNode clinit(ClassNode host) {
		return method(host, "<clinit>");
	}

	private static ClassNode codecMixin() {
		ClassNode mixin = new ClassNode();
		mixin.name = FabricNetworkingMixinAdapter.CODEC_MIXIN;
		mixin.fields.add(new FieldNode(Opcodes.ACC_PRIVATE, "customPayloadTypeProvider",
				"Lnet/fabricmc/fabric/impl/networking/CustomPayloadTypeProvider;", null, null));
		mixin.methods.add(new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null));

		MethodNode setter = new MethodNode(Opcodes.ACC_PUBLIC, "fabric_setPacketCodecProvider",
				"(Lnet/fabricmc/fabric/impl/networking/CustomPayloadTypeProvider;)V", null, null);
		setter.instructions.add(new InsnNode(Opcodes.RETURN));
		mixin.methods.add(setter);

		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "wrapGetCodec", WRAP_GET_DESC, null, null);
		handler.visibleAnnotations = new ArrayList<>(List.of(wrapOperation(
				List.of("writeCap(Lnet/minecraft/network/FriendlyByteBuf;Ljava/lang/Object;)V",
						"decode(Lnet/minecraft/network/RegistryFriendlyByteBuf;)Ljava/lang/Object;"))));
		handler.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		handler.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, OPERATION_OWNER, "call",
				"()Ljava/lang/Object;", true));
		handler.instructions.add(new InsnNode(Opcodes.ARETURN));
		mixin.methods.add(handler);
		return mixin;
	}

	private static ClassNode codecTwin() {
		ClassNode twin = new ClassNode();
		twin.name = FabricNetworkingMixinAdapter.CODEC_TWIN;
		MethodNode find = new MethodNode(Opcodes.ACC_PRIVATE, "findCodec",
				"(Lnet/minecraft/resources/ResourceLocation;)" + STREAM_CODEC, null, null);
		find.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		find.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		find.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		find.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		find.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		find.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/forbric/kernel/interop/PayloadInterop",
				"findCodec",
				"(Ljava/util/Map;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
						+ "Ljava/lang/Object;", false));
		find.instructions.add(new InsnNode(Opcodes.ARETURN));
		twin.methods.add(find);
		return twin;
	}

	private static AnnotationNode wrapOperation(List<String> methods) {
		AnnotationNode annotation = new AnnotationNode(WRAP);
		annotation.values = new ArrayList<>();
		annotation.values.add("method");
		annotation.values.add(new ArrayList<>(methods));
		return annotation;
	}

	private static MethodNode method(ClassNode owner, String name) {
		for (MethodNode m : owner.methods) if (name.equals(m.name)) return m;
		return null;
	}
}

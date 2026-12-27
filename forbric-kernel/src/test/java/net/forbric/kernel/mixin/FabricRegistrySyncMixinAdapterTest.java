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
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Exercises the registry-sync client mixin drop against synthetic merged-host and mixin shapes. */
@ResourceLock("system-properties")
class FabricRegistrySyncMixinAdapterTest {
	private static final String BLOCK_MIXIN = "net/fabricmc/fabric/mixin/registry/sync/client/BlockColorsMixin";
	private static final String ITEM_MIXIN = "net/fabricmc/fabric/mixin/registry/sync/client/ItemColorsMixin";
	private static final String PARTICLE_MIXIN = "net/fabricmc/fabric/mixin/registry/sync/client/ParticleManagerMixin";
	private static final String BLOCK_HOST = "net/minecraft/client/color/block/BlockColors";
	private static final String ITEM_HOST = "net/minecraft/client/color/item/ItemColors";
	private static final String PARTICLE_HOST = "net/minecraft/client/particle/ParticleEngine";
	private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";
	private static final String CALLBACK_INFO = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
	private static final String ID_MAPPER = "Lnet/minecraft/core/IdMapper;";
	private static final String INT2OBJECT = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;";
	private static final String ID_LIST_TRACKER = "net/fabricmc/fabric/impl/registry/sync/trackers/IdListTracker";
	private static final String ID_LIST_DESC = "(Lnet/minecraft/core/Registry;Ljava/lang/String;" + ID_MAPPER + ")V";
	private static final String INT2OBJECT_TRACKER =
			"net/fabricmc/fabric/impl/registry/sync/trackers/Int2ObjectMapTracker";
	private static final String INT2OBJECT_DESC = "(Lnet/minecraft/core/Registry;Ljava/lang/String;" + INT2OBJECT + ")V";

	private record Shape(String mixin, String host, String hostMapField, String shadowName, String shadowDesc,
			String handlerName, String handlerDesc, String selector, String trackerOwner, String trackerDesc) {
	}

	private static final Shape BLOCK = new Shape(BLOCK_MIXIN, BLOCK_HOST, "blockColors", "field_1995", ID_MAPPER,
			"create", "(" + CALLBACK_INFO + ")V", "<init>", ID_LIST_TRACKER, ID_LIST_DESC);
	private static final Shape ITEM = new Shape(ITEM_MIXIN, ITEM_HOST, "itemColors", "field_1996", ID_MAPPER,
			"create", "(" + CALLBACK_INFO + ")V", "<init>", ID_LIST_TRACKER, ID_LIST_DESC);
	private static final Shape PARTICLE = new Shape(PARTICLE_MIXIN, PARTICLE_HOST, "providers", "field_3835",
			INT2OBJECT, "onInit", "(Lnet/minecraft/client/multiplayer/ClientLevel;"
					+ "Lnet/minecraft/client/renderer/texture/TextureManager;" + CALLBACK_INFO + ")V",
			"<init>(Lnet/minecraft/client/multiplayer/ClientLevel;"
					+ "Lnet/minecraft/client/renderer/texture/TextureManager;)V",
			INT2OBJECT_TRACKER, INT2OBJECT_DESC);

	@AfterEach void reset() { System.clearProperty(FabricRegistrySyncMixinAdapter.PROPERTY); }

	@Test void theThreeMeasuredClientMixinsDropTheirShadowFieldAndHook() {
		for (Shape shape : List.of(BLOCK, ITEM, PARTICLE)) {
			ClassNode mixin = mixin(shape);
			assertTrue(FabricRegistrySyncMixinAdapter.matches(mixin));
			assertEquals(1, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(shape)::get), shape.mixin);
			assertEquals(0, mixin.fields.size(), shape.mixin);
			assertEquals(0, mixin.methods.size(), shape.mixin);
			assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(shape)::get), shape.mixin);
		}
	}

	@Test void aHostThatStillDeclaresTheShadowedNumericMapIsRefused() {
		ClassNode mixin = mixin(BLOCK);
		Map<String, ClassNode> hosts = hosts(BLOCK);
		hosts.get(BLOCK_HOST).fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "field_1995", ID_MAPPER, null, null));
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts::get));
		assertEquals(1, mixin.fields.size());
		assertEquals(1, mixin.methods.size());
	}

	@Test void aHostWithoutItsObjectKeyedMapIsRefused() {
		ClassNode mixin = mixin(ITEM);
		Map<String, ClassNode> hosts = hosts(ITEM);
		hosts.get(ITEM_HOST).fields.clear();
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts::get));
	}

	@Test void aMovedTrackerCallOrSecondShadowReadIsRefused() {
		Shape shape = PARTICLE;
		ClassNode mixin = mixin(shape);
		MethodNode hook = mixin.methods.getFirst();
		hook.instructions.insert(new VarInsnNode(Opcodes.ALOAD, 0));
		hook.instructions.insert(new FieldInsnNode(Opcodes.GETFIELD, shape.mixin, shape.shadowName, shape.shadowDesc));
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(shape)::get));

		mixin = mixin(shape);
		hook = mixin.methods.getFirst();
		for (int i = 0; i < hook.instructions.size(); i++) {
			if (hook.instructions.get(i) instanceof MethodInsnNode call && call.owner.equals(shape.trackerOwner)) {
				hook.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, shape.trackerOwner, "apply", shape.trackerDesc, false));
			}
		}
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(shape)::get));
	}

	@Test void aNonInitSelectorOrANonReturnAnchorIsRefused() {
		ClassNode mixin = mixin(BLOCK);
		AnnotationNode inject = annotation(mixin.methods.getFirst(), INJECT);
		inject.values.clear();
		link(inject, "method", List.of("tick"));
		link(inject, "at", List.of(at("RETURN", null)));
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(BLOCK)::get));

		mixin = mixin(BLOCK);
		inject = annotation(mixin.methods.getFirst(), INJECT);
		inject.values.clear();
		link(inject, "method", List.of("<init>"));
		link(inject, "at", List.of(at("HEAD", null)));
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(BLOCK)::get));
	}

	@Test void aHandlerUsedElsewhereOrAFieldReadFromElsewhereIsRefused() {
		ClassNode mixin = mixin(BLOCK);
		MethodNode hook = mixin.methods.getFirst();
		MethodNode caller = new MethodNode(Opcodes.ACC_PRIVATE, "other", "()V", null, null);
		caller.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, BLOCK_MIXIN, "create",
				"(" + CALLBACK_INFO + ")V", false));
		caller.instructions.add(new InsnNode(Opcodes.RETURN));
		mixin.methods.add(caller);
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(BLOCK)::get));

		mixin = mixin(BLOCK);
		MethodNode reader = new MethodNode(Opcodes.ACC_PRIVATE, "reader", "()V", null, null);
		reader.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		reader.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, BLOCK_MIXIN, "field_1995", ID_MAPPER));
		reader.instructions.add(new InsnNode(Opcodes.POP));
		reader.instructions.add(new InsnNode(Opcodes.RETURN));
		mixin.methods.add(reader);
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin, hosts(BLOCK)::get));
	}

	@Test void anUnmeasuredMixinAndThePropertyOffAreRefused() {
		ClassNode other = mixin(BLOCK);
		other.name = "net/fabricmc/fabric/mixin/registry/sync/client/OtherMixin";
		assertFalse(FabricRegistrySyncMixinAdapter.matches(other));
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(other, hosts(BLOCK)::get));

		System.setProperty(FabricRegistrySyncMixinAdapter.PROPERTY, "off");
		assertEquals(0, FabricRegistrySyncMixinAdapter.adapt(mixin(BLOCK), hosts(BLOCK)::get));
	}

	private static ClassNode mixin(Shape shape) {
		ClassNode mixin = new ClassNode();
		mixin.name = shape.mixin;
		FieldNode shadow = new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, shape.shadowName, shape.shadowDesc,
				null, null);
		shadow.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode(SHADOW)));
		mixin.fields.add(shadow);

		MethodNode hook = new MethodNode(Opcodes.ACC_PRIVATE, shape.handlerName, shape.handlerDesc, null, null);
		hook.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		hook.instructions.add(new LdcInsnNode("providers"));
		hook.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		hook.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, shape.mixin, shape.shadowName, shape.shadowDesc));
		hook.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, shape.trackerOwner, "register",
				shape.trackerDesc, false));
		hook.instructions.add(new InsnNode(Opcodes.RETURN));
		AnnotationNode inject = new AnnotationNode(INJECT);
		link(inject, "method", List.of(shape.selector));
		link(inject, "at", List.of(at("RETURN", null)));
		hook.visibleAnnotations = new ArrayList<>(List.of(inject));
		mixin.methods.add(hook);
		return mixin;
	}

	private static Map<String, ClassNode> hosts(Shape shape) {
		ClassNode host = new ClassNode();
		host.name = shape.host;
		host.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, shape.hostMapField,
				"Ljava/util/Map;", null, null));
		Map<String, ClassNode> hosts = new HashMap<>();
		hosts.put(shape.host, host);
		return hosts;
	}

	private static AnnotationNode at(String value, String target) {
		AnnotationNode at = new AnnotationNode(AT);
		link(at, "value", value);
		if (target != null) link(at, "target", target);
		return at;
	}

	private static void link(AnnotationNode annotation, String key, Object value) {
		if (annotation.values == null) annotation.values = new ArrayList<>();
		annotation.values.add(key);
		annotation.values.add(value);
	}

	private static AnnotationNode annotation(MethodNode handler, String descriptor) {
		for (AnnotationNode a : handler.visibleAnnotations) if (descriptor.equals(a.desc)) return a;
		throw new AssertionError("missing annotation " + descriptor + " on " + handler.name);
	}
}

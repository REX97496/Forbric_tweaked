package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/** How {@link MixinAccessorRebind} names the field of an accessor method Mixin gives no explicit value. */
class MixinAccessorRebindTest {
	private static final String TARGET = "net/minecraft/client/renderer/texture/SpriteContents$FrameInfo";
	private static final String ACCESSOR = "Lorg/spongepowered/asm/mixin/gen/Accessor;";

	@Test
	void aBeanNamedAccessorAsksForTheFieldMixinInflectsFromItsPrefix() {
		assertEquals("index", MixinAccessorRebind.inferredFieldName("getIndex"));
		assertEquals("time", MixinAccessorRebind.inferredFieldName("getTime"));
		assertEquals("ready", MixinAccessorRebind.inferredFieldName("isReady"));
		assertEquals("index", MixinAccessorRebind.inferredFieldName("setIndex"));
		assertEquals("value", MixinAccessorRebind.inferredFieldName("value"));
	}

	@Test
	void anInflectedNameThatMatchesADeclaredFieldNeedsNoAnnotationRewrite() {
		ClassNode frameInfo = new ClassNode();
		frameInfo.name = TARGET;
		frameInfo.superName = "java/lang/Object";
		frameInfo.fields.add(new FieldNode(Opcodes.ACC_FINAL, "index", "I", null, null));
		frameInfo.fields.add(new FieldNode(Opcodes.ACC_FINAL, "time", "I", null, null));

		ClassNode mixin = accessorMixin();
		MethodNode getIndex = accessorMethod("getIndex", "()I");
		MethodNode getTime = accessorMethod("getTime", "()I");
		mixin.methods.add(getIndex);
		mixin.methods.add(getTime);

		MixinAccessorRebind.bind(mixin, name -> TARGET.equals(name) ? frameInfo : null);

		assertNull(accessorValue(getIndex));
		assertNull(accessorValue(getTime));
	}

	@Test
	void aMethodWithoutABeanPrefixStillRefusesToGuessBetweenSameTypedFields() {
		ClassNode frameInfo = new ClassNode();
		frameInfo.name = TARGET;
		frameInfo.superName = "java/lang/Object";
		frameInfo.fields.add(new FieldNode(Opcodes.ACC_FINAL, "index", "I", null, null));
		frameInfo.fields.add(new FieldNode(Opcodes.ACC_FINAL, "time", "I", null, null));

		ClassNode mixin = accessorMixin();
		MethodNode accessor = accessorMethod("value", "()I");
		mixin.methods.add(accessor);

		MixinAccessorRebind.bind(mixin, name -> TARGET.equals(name) ? frameInfo : null);

		assertNull(accessorValue(accessor));
	}

	@Test
	void aConstructorFactoryInvokerMatchesTheTargetsPrivateConstructor() {
		ClassNode chunkRenderTypeSet = new ClassNode();
		chunkRenderTypeSet.name = "net/neoforged/neoforge/client/ChunkRenderTypeSet";
		chunkRenderTypeSet.superName = "java/lang/Object";
		chunkRenderTypeSet.methods.add(new MethodNode(Opcodes.ACC_PRIVATE, "<init>", "(Ljava/util/BitSet;)V", null, null));

		MethodNode factory = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "create",
				"(Ljava/util/BitSet;)Lnet/neoforged/neoforge/client/ChunkRenderTypeSet;", null, null);
		AnnotationNode invoker = new AnnotationNode("Lorg/spongepowered/asm/mixin/gen/Invoker;");
		invoker.values = new ArrayList<>(List.of("value", "<init>"));
		factory.visibleAnnotations = new ArrayList<>(List.of(invoker));

		assertTrue(MixinAccessorRebind.declaresFactoryConstructor(factory, List.of(chunkRenderTypeSet)));
	}
	private static ClassNode accessorMixin() {
		ClassNode mixin = new ClassNode();
		mixin.name = "example/FrameInfoAccessor";
		mixin.superName = "java/lang/Object";
		AnnotationNode target = new AnnotationNode("Lorg/spongepowered/asm/mixin/Mixin;");
		target.values = new ArrayList<>(List.of("value", List.of(Type.getObjectType(TARGET))));
		mixin.visibleAnnotations = new ArrayList<>(List.of(target));
		return mixin;
	}

	private static MethodNode accessorMethod(String name, String descriptor) {
		MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, name, descriptor, null, null);
		method.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode(ACCESSOR)));
		return method;
	}

	private static String accessorValue(MethodNode method) {
		AnnotationNode annotation = method.visibleAnnotations.get(0);
		if (annotation.values == null) return null;
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			if ("value".equals(annotation.values.get(i))) return String.valueOf(annotation.values.get(i + 1));
		}
		return null;
	}
}

package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

class MixinRefmapTargetsTest {
	@Test
	void injectorMethodAndNestedAtTargetAreResolvedLikeMixinWillResolveThem() {
		byte[] original = mixinBytes();
		byte[] judged = MixinRefmapTargets.asLoaded(original,
				(mixin, selector) -> mixin.equals("test/mixin/Example") ? switch (selector) {
					case "redirectHost" -> "Lnet/minecraft/Foo;redirectHost()V";
					case "YarnCall" -> "Lnet/minecraft/Foo;mappedCall()V";
					case "YarnField" -> "Lnet/minecraft/Foo;mappedField:I";
					default -> null;
				} : null);
		ClassNode node = new ClassNode();
		new ClassReader(judged).accept(node, 0);
		MethodNode handler = node.methods.get(0);
		AnnotationNode redirect = handler.visibleAnnotations.get(0);
		assertEquals("Lnet/minecraft/Foo;redirectHost()V", ((List<?>) redirect.values.get(1)).get(0));
		AnnotationNode inject = handler.visibleAnnotations.get(1);
		assertEquals("Lnet/minecraft/Foo;redirectHost()V", ((List<?>) inject.values.get(1)).get(0));
		AnnotationNode at = (AnnotationNode) ((List<?>) inject.values.get(3)).get(0);
		assertEquals("Lnet/minecraft/Foo;mappedCall()V", at.values.get(3));
		AnnotationNode slice = (AnnotationNode) inject.values.get(5);
		AnnotationNode from = (AnnotationNode) slice.values.get(1);
		assertEquals("Lnet/minecraft/Foo;mappedField:I", from.values.get(3));
		assertEquals("untouched", at.values.get(5));
	}

	@Test
	void anUnansweredSelectorLeavesTheClassBytesAlone() {
		byte[] original = mixinBytes();
		byte[] judged = MixinRefmapTargets.asLoaded(original, (mixin, selector) -> null);
		assertSame(original, judged);
	}

	private static byte[] mixinBytes() {
		ClassNode node = new ClassNode();
		node.version = Opcodes.V17;
		node.access = Opcodes.ACC_PUBLIC;
		node.name = "test/mixin/Example";
		node.superName = "java/lang/Object";
		MethodNode handler = new MethodNode(Opcodes.ACC_PRIVATE, "handler", "()V", null, null);
		AnnotationNode redirect = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Redirect;");
		redirect.values = new ArrayList<>(Arrays.asList("method",
				new ArrayList<>(List.of("redirectHost"))));
		AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		at.values = new ArrayList<>(Arrays.asList("value", "INVOKE", "target", "YarnCall", "target2", "untouched"));
		AnnotationNode inject = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Inject;");
		inject.values = new ArrayList<>(Arrays.asList("method",
				new ArrayList<>(List.of("redirectHost")), "at", new ArrayList<>(List.of(at))));
		AnnotationNode slice = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/Slice;");
		AnnotationNode from = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
		from.values = new ArrayList<>(Arrays.asList("value", "FIELD", "target", "YarnField"));
		slice.values = new ArrayList<>(Arrays.asList("from", from));
		inject.values.add("slice");
		inject.values.add(slice);
		handler.visibleAnnotations = new ArrayList<>(List.of(redirect, inject));
		node.methods.add(handler);
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		byte[] bytes = writer.toByteArray();
		assertTrue(bytes.length > 0);
		return bytes;
	}
}

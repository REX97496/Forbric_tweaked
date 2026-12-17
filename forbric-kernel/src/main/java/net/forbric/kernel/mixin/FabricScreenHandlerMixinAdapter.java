/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Points fabric-screen-handler-api-v1's three {@code ServerPlayer} handlers at the {@code openMenu} overload the
 * merged body actually lives in.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}): {@code ServerPlayer.openMenu(MenuProvider)OptionalInt}
 * is a pure delegate ({@code aload_0; aload_1; invokedynamic Consumer; invokevirtual openMenu(MenuProvider,
 * Consumer)OptionalInt; areturn}); the body — the {@code closeContainer()}/{@code doCloseContainer()} branch, the
 * menu creation, the {@code connection.send(Packet)} and the {@code containerMenu = menu} store — is all in
 * {@code openMenu(MenuProvider, Consumer)OptionalInt}. NeoForge's signature (the extra {@code Consumer} for the
 * {@code RegistryFriendlyByteBuf} writer) is the one the merge kept. The mixin applies only partially (5/8 anchors)
 * and all three handlers are skipped as "did not attach", so extended-screen-handler factories never get their
 * opening packet sent through {@code Networking.sendOpenPacket}:
 *
 * <ul>
 *   <li>{@code fabric_closeHandledScreenIfAllowed(ServerPlayer, MenuProvider)} is an {@code @Redirect} of the
 *       Yarn-spelled {@code ServerPlayerEntity.closeHandledScreen()V} (refmap: {@code ServerPlayer.closeContainer});</li>
 *   <li>{@code fabric_replaceVanillaScreenPacket(ServerGamePacketListenerImpl, Packet, MenuProvider)} is an
 *       {@code @Redirect} of {@code ServerPlayNetworkHandler.sendPacket(Packet)V} (refmap: {@code send(Packet)});</li>
 *   <li>{@code fabric_storeOpenedScreenHandler(MenuProvider, CallbackInfoReturnable, AbstractContainerMenu)} is an
 *       {@code @Inject} on that same {@code sendPacket} call capturing the one in-scope local — the frame at
 *       {@code send(Packet)} in the merged body is {@code (AbstractContainerMenu slot 3, byte[] slot 4)}, so the
 *       captured prefix is the {@code AbstractContainerMenu} the handler already declares.</li>
 * </ul>
 *
 * <p>The move is only made when the target proves it: the 2-arg overload exists and calls {@code closeContainer()V}
 * exactly once and {@code send(Packet)} exactly once. Each handler is then wrapped the way {@link MixinHandlerShim}
 * wraps arguments: a new outer method of the same name carries the injector (with the selector and the {@code @At}
 * target rewritten to the merged names and the {@code Consumer} argument added where Mixin expects the target
 * method's arguments), and the original body is renamed and called by it. The body is not touched — its frames, LVT
 * and parameter slots are the ones javac wrote.
 *
 * <p>{@code -Dforbric.fabricScreenHandler=off} leaves the mixin as written.
 */
public final class FabricScreenHandlerMixinAdapter {
	/** {@code off} leaves every handler as written. */
	public static final String PROPERTY = "forbric.fabricScreenHandler";

	private static final String TARGET = "net/minecraft/server/level/ServerPlayer";
	private static final String MIXIN = "net/fabricmc/fabric/mixin/screenhandler/ServerPlayerEntityMixin";
	private static final String OPEN_ONE = "openMenu(Lnet/minecraft/world/MenuProvider;)Ljava/util/OptionalInt;";
	private static final String OPEN_TWO = "openMenu(Lnet/minecraft/world/MenuProvider;Ljava/util/function/Consumer;)Ljava/util/OptionalInt;";
	private static final String CONSUMER = "Ljava/util/function/Consumer;";
	private static final String CALLBACK_RET = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
	private static final String CLOSE_OLD = "Lnet/minecraft/server/network/ServerPlayerEntity;closeHandledScreen()V";
	private static final String CLOSE_NEW = "Lnet/minecraft/server/level/ServerPlayer;closeContainer()V";
	private static final String SEND_OLD = "Lnet/minecraft/server/network/ServerPlayNetworkHandler;sendPacket(Lnet/minecraft/network/packet/Packet;)V";
	private static final String SEND_NEW = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;send(Lnet/minecraft/network/protocol/Packet;)V";

	/**
	 * One handler shape: the descriptor it has, the descriptor the outer wrapper gets (with the {@code Consumer}
	 * where Mixin expects the target method's arguments), the {@code @At} target it names and the merged one, the
	 * slots of the original handler's parameters in the outer (this=0, then the forwarded ones), and the outer's
	 * stack/locals.
	 */
	private record Shape(String handlerDesc, String outerDesc, String atOld, String atNew, int[] forward, int stack,
			int locals) {
	}

	private static final List<Shape> SHAPES = List.of(
			new Shape("(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/MenuProvider;)V",
					"(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/MenuProvider;" + CONSUMER + ")V",
					CLOSE_OLD, CLOSE_NEW, new int[] { 1, 2 }, 3, 4),
			new Shape("(Lnet/minecraft/world/MenuProvider;" + CALLBACK_RET
					+ "Lnet/minecraft/world/inventory/AbstractContainerMenu;)V",
					"(Lnet/minecraft/world/MenuProvider;" + CONSUMER + CALLBACK_RET
							+ "Lnet/minecraft/world/inventory/AbstractContainerMenu;)V",
					SEND_OLD, SEND_NEW, new int[] { 1, 3, 4 }, 4, 5),
			new Shape("(Lnet/minecraft/server/network/ServerGamePacketListenerImpl;Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/world/MenuProvider;)V",
					"(Lnet/minecraft/server/network/ServerGamePacketListenerImpl;Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/world/MenuProvider;"
							+ CONSUMER + ")V",
					SEND_OLD, SEND_NEW, new int[] { 1, 2, 3 }, 4, 5));

	private FabricScreenHandlerMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;
		if (!MixinFit.mixinTargets(mixin).equals(List.of(TARGET))) return 0;
		ClassNode target = targets.apply(TARGET);
		if (target == null || target.methods == null) return 0;
		// The 2-arg overload is the body NeoForge's patch kept; the 1-arg one delegates to it.
		MethodNode body = method(target, "openMenu",
				"(Lnet/minecraft/world/MenuProvider;" + CONSUMER + ")Ljava/util/OptionalInt;");
		if (body == null) return 0;
		if (calls(body, "net/minecraft/server/level/ServerPlayer", "closeContainer", "()V") != 1) return 0;
		if (calls(body, "net/minecraft/server/network/ServerGamePacketListenerImpl", "send",
				"(Lnet/minecraft/network/protocol/Packet;)V") != 1) return 0;

		int moved = 0;
		List<MethodNode> added = new ArrayList<>();
		for (MethodNode handler : new ArrayList<>(mixin.methods)) {
			Shape shape = shapeOf(handler);
			if (shape == null) continue;
			AnnotationNode injector = MixinFit.injectorOf(handler);
			if (injector == null) continue;
			List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
			if (!selectors.equals(List.of(OPEN_ONE))) continue;
			List<AnnotationNode> ats = MixinFit.atNodes(injector);
			if (ats.size() != 1) continue;
			if (!"INVOKE".equals(MixinFit.value(ats.get(0), "value"))) continue;
			if (!shape.atOld().equals(MixinFit.value(ats.get(0), "target"))) continue;

			set(injector, "method", new ArrayList<>(List.of(OPEN_TWO)));
			set(ats.get(0), "target", shape.atNew());

			String inner = MixinHandlerShim.asideName(mixin.name, handler.name, "$forbricscreen");
			MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name, shape.outerDesc(), null,
					null);
			outer.visibleAnnotations = new ArrayList<>(List.of(injector));
			outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			for (int slot : shape.forward()) outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, slot));
			outer.instructions.add(MixinHandlerShim.callOwn(mixin, false, inner, handler.desc));
			outer.instructions.add(new InsnNode(Opcodes.RETURN));
			outer.maxStack = shape.stack();
			outer.maxLocals = shape.locals();

			handler.visibleAnnotations = without(handler.visibleAnnotations, injector);
			handler.invisibleAnnotations = without(handler.invisibleAnnotations, injector);
			handler.name = inner;
			added.add(outer);
			moved++;
		}
		if (moved > 0) {
			if (mixin.methods == null) mixin.methods = new ArrayList<>();
			mixin.methods.addAll(added);
			ForbricLog.info("[Forbric/Mixin] %s: %d handler(s) moved to ServerPlayer.openMenu(MenuProvider, Consumer)"
					+ " - the 1-arg overload is a delegate in the merged base and the body (closeContainer /"
					+ " send(Packet)) lives in the 2-arg one", mixin.name.replace('/', '.'), moved);
		}
		return moved;
	}

	private static Shape shapeOf(MethodNode handler) {
		for (Shape shape : SHAPES) {
			if (shape.handlerDesc().equals(handler.desc)) return shape;
		}
		return null;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode method : owner.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	private static int calls(MethodNode body, String owner, String name, String desc) {
		int count = 0;
		for (org.objectweb.asm.tree.AbstractInsnNode insn : body.instructions) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
					&& call.desc.equals(desc)) {
				count++;
			}
		}
		return count;
	}

	private static void set(AnnotationNode annotation, String key, Object value) {
		for (int i = 0; i < annotation.values.size(); i += 2) {
			if (key.equals(annotation.values.get(i))) {
				annotation.values.set(i + 1, value);
				return;
			}
		}
		annotation.values.add(key);
		annotation.values.add(value);
	}

	private static List<AnnotationNode> without(List<AnnotationNode> annotations, AnnotationNode remove) {
		if (annotations == null) return null;
		List<AnnotationNode> out = new ArrayList<>(annotations);
		out.removeIf(a -> a == remove);
		return out;
	}
}

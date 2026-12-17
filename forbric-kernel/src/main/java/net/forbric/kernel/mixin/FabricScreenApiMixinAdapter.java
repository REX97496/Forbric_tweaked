/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Points fabric-screen-api-v1's {@code ScreenEvents.BeforeRender}/{@code AfterRender} wrapper at the screen-render
 * call the merged {@code GameRenderer.render} actually makes.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}): {@code GameRenderer.render(DeltaTracker, boolean)}
 * contains no call of {@code Screen.renderWithTooltip(GuiGraphics, int, int, float)} at all (the string does not
 * occur in the method) and exactly one call of the static
 * {@code ClientHooks.drawScreen(Screen, GuiGraphics, int, int, float)} — NeoForge's patch moved the screen render
 * behind that hook. The mixin's {@code @WrapOperation} is written against the vanilla virtual call
 * {@code Screen.renderWithTooltip(DrawContext, IIF)V} (Yarn spelling; the refmap answers
 * {@code Screen.renderWithTooltip(GuiGraphics, IIF)V}), so the anchor resolves against nothing and the handler is
 * skipped as "did not attach" (fit: 1/2 anchors resolve, missing {@code @At(INVOKE) Screen.renderWithTooltip in
 * GameRenderer.render}). Every {@code ScreenEvents.BEFORE_RENDER}/{@code AFTER_RENDER} listener a Fabric mod
 * registers for a screen is never called.
 *
 * <p>The two call shapes are interchangeable for the wrapper: the vanilla virtual call's receiver
 * ({@code Screen}) and four arguments ({@code GuiGraphics, int, int, float}) are exactly the static hook's five
 * arguments, so the handler signature the mixin already has —
 * {@code (Screen, GuiGraphics, int, int, float, Operation<Void>)V} — is the one MixinExtras expects for a
 * {@code @WrapOperation} on {@code ClientHooks.drawScreen}. The handler is not touched; only the {@code @At}
 * target is re-pointed, and only when the host proves the move (the vanilla call is absent, the hook call is
 * unique). {@code -Dforbric.fabricScreenApi=off} leaves the mixin as written.
 */
public final class FabricScreenApiMixinAdapter {
	/** {@code off} leaves the anchor as written. */
	public static final String PROPERTY = "forbric.fabricScreenApi";

	private static final String MIXIN = "net/fabricmc/fabric/mixin/screen/GameRendererMixin";
	private static final String TARGET = "net/minecraft/client/renderer/GameRenderer";
	private static final String HOST = "render(Lnet/minecraft/client/DeltaTracker;Z)V";
	/** The Yarn-spelled target the mixin jar carries by default. */
	private static final String OLD_YARN = "Lnet/minecraft/client/gui/screen/Screen;renderWithTooltip(Lnet/minecraft/client/gui/DrawContext;IIF)V";
	/** The same call after the guest jar's refmap (or {@code -Dforbric.rewriteAtTargets}) has answered it. */
	private static final String OLD_MAPPED = "Lnet/minecraft/client/gui/screens/Screen;renderWithTooltip(Lnet/minecraft/client/gui/GuiGraphics;IIF)V";
	private static final String VANILLA_CALL = "Lnet/minecraft/client/gui/screens/Screen;renderWithTooltip(Lnet/minecraft/client/gui/GuiGraphics;IIF)V";
	private static final String HOOK = "net/neoforged/neoforge/client/ClientHooks";
	private static final String HOOK_DESC = "(Lnet/minecraft/client/gui/screens/Screen;Lnet/minecraft/client/gui/GuiGraphics;IIF)V";
	private static final String HANDLER_DESC = "(Lnet/minecraft/client/gui/screens/Screen;Lnet/minecraft/client/gui/GuiGraphics;IIFLcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)V";

	private FabricScreenApiMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;
		if (!MixinFit.mixinTargets(mixin).equals(List.of(TARGET))) return 0;
		ClassNode target = targets.apply(TARGET);
		if (target == null || target.methods == null) return 0;
		MethodNode host = method(target, "render", "(Lnet/minecraft/client/DeltaTracker;Z)V");
		if (host == null) return 0;
		// The proof: the vanilla call the wrapper was written for is gone from the merged body, and the hook call
		// that took its place (same receiver+arguments) appears exactly once there.
		if (calls(host, VANILLA_CALL) != 0) return 0;
		if (calls(host, "L" + HOOK + ";drawScreen" + HOOK_DESC) != 1) return 0;

		int moved = 0;
		for (MethodNode handler : mixin.methods) {
			if (!"onRenderScreen".equals(handler.name)) continue;
			if (!HANDLER_DESC.equals(handler.desc)) continue;
			AnnotationNode injector = MixinFit.injectorOf(handler);
			if (injector == null) continue;
			List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
			if (!selectors.equals(List.of(HOST))) continue;
			List<AnnotationNode> ats = MixinFit.atNodes(injector);
			if (ats.size() != 1) continue;
			AnnotationNode at = ats.get(0);
			if (!"INVOKE".equals(MixinFit.value(at, "value"))) continue;
			Object ordinal = MixinFit.value(at, "ordinal");
			if (ordinal != null && !Integer.valueOf(0).equals(ordinal)) continue;
			Object spelled = MixinFit.value(at, "target");
			if (!(spelled instanceof String s) || !(OLD_YARN.equals(s) || OLD_MAPPED.equals(s))) continue;

			String replacement = "L" + HOOK + ";drawScreen" + HOOK_DESC;
			set(at, "target", replacement);
			moved++;
			ForbricLog.info("[Forbric/Mixin] %s.onRenderScreen: @At(INVOKE) %s now names %s, the screen-render call the"
					+ " merged %s keeps (fabric-screen-api-v1's BeforeRender/AfterRender wrap it there)", mixin.name
							.replace('/', '.'), s, replacement, HOST);
		}
		return moved;
	}

	private static MethodNode method(ClassNode target, String name, String desc) {
		for (MethodNode method : target.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	/** How many calls of the {@code Lowner;name(desc)ret} selector a method body makes. */
	private static int calls(MethodNode body, String selector) {
		int paren = selector.indexOf('(');
		int semi = selector.lastIndexOf(';', paren);
		if (paren <= 0 || semi <= 0) return 0;
		String owner = selector.substring(1, semi);
		String name = selector.substring(semi + 1, paren);
		String desc = selector.substring(paren);
		int count = 0;
		for (AbstractInsnNode insn : body.instructions.toArray()) {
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
}

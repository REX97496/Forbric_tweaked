/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Drops fabric-object-builder-api-v1's two dead handlers on the merged base.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) and against the remapped guest jar:
 * <ul>
 * <li>{@code TradeOffersTypeAwareBuyForOneEmeraldFactoryMixin.disableVanillaCheck} is a {@code @Redirect} on
 * {@code DefaultedRegistry.stream()} inside {@code VillagerTrades$EmeraldsForVillagerTypeItem(int, int, int, Map)}.
 * The merged constructor only stores the four fields (offsets 0–25, one call, {@code Object.<init>}); the
 * registry scan that threw "Missing trade for villager type" is gone — the two synthetic {@code lambda$new$0} /
 * {@code lambda$new$1} methods survive in the class but nothing calls them. There is no stream call anywhere in the
 * merged class, so the redirect has no anchor; the mixin's other handler ({@code failOnNullItem}, anchored on
 * {@code new MerchantOffer} in {@code getOffer}) is untouched. A trade map that skips a villager type is already
 * accepted by the merged constructor, which is exactly what Fabric's redirect produced.
 * <li>{@code HangingSignEditScreenMixin.init} wraps Yarn's {@code Identifier.ofVanilla(String)} inside
 * {@code HangingSignEditScreen(SignBlockEntity, boolean, boolean)}. The merged constructor builds the texture as
 * {@code ResourceLocation.parse(this.woodType.name() + ".png").withPrefix("textures/gui/hanging_signs/")}; for a
 * plain name that is {@code minecraft:textures/gui/hanging_signs/<name>.png}, and for a namespaced modded wood
 * type ({@code mod:name}) {@code parse} splits the namespace off and {@code withPrefix} prepends the folder to the
 * path, yielding {@code mod:textures/gui/hanging_signs/<name>.png} — byte-for-byte the id Fabric's handler built
 * ({@code parse(woodType.name()).withPath(path -> "textures/gui/hanging_signs/" + path + ".png")}). With the
 * {@code withDefaultNamespace} call gone from the merged constructor the wrap has no anchor and nothing left to
 * change.
 * </ul>
 *
 * <p>Each drop checks the host shape first (no registry stream in the merged trade class; exactly one
 * {@code ResourceLocation.parse(String)} followed by one {@code ResourceLocation.withPrefix(String)} and no
 * {@code withDefaultNamespace} in the merged screen constructor), then confirms the handler and its injector
 * annotation are the ones measured and that nothing else in the mixin calls it. {@code
 * -Dforbric.fabricObjectBuilder=off} leaves both mixins as fabric-api wrote them.
 */
public final class FabricObjectBuilderMixinAdapter {
	/** {@code off} leaves the handlers in place. */
	public static final String PROPERTY = "forbric.fabricObjectBuilder";

	static final String TRADE_MIXIN = "net/fabricmc/fabric/mixin/object/builder/"
			+ "TradeOffersTypeAwareBuyForOneEmeraldFactoryMixin";
	static final String SIGN_MIXIN = "net/fabricmc/fabric/mixin/object/builder/client/HangingSignEditScreenMixin";
	static final String TRADE_TARGET = "net/minecraft/world/entity/npc/VillagerTrades$EmeraldsForVillagerTypeItem";
	static final String SIGN_TARGET = "net/minecraft/client/gui/screens/inventory/HangingSignEditScreen";
	static final String LOCATION = "net/minecraft/resources/ResourceLocation";

	static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	static final String WRAP_OPERATION =
			"Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";

	static final String TRADE_HANDLER = "disableVanillaCheck";
	static final String TRADE_HANDLER_DESC =
			"(Lnet/minecraft/core/DefaultedRegistry;)Ljava/util/stream/Stream;";
	static final String TRADE_CTOR = "(IIILjava/util/Map;)V";
	static final String TRADE_GET_OFFER = "(Lnet/minecraft/world/entity/Entity;"
			+ "Lnet/minecraft/util/RandomSource;)Lnet/minecraft/world/item/trading/MerchantOffer;";
	static final String MERCHANT_OFFER = "net/minecraft/world/item/trading/MerchantOffer";
	static final String YARN_REGISTRY_STREAM =
			"Lnet/minecraft/registry/DefaultedRegistry;stream()Ljava/util/stream/Stream;";
	static final String MOJ_REGISTRY_STREAM =
			"Lnet/minecraft/core/DefaultedRegistry;stream()Ljava/util/stream/Stream;";

	static final String SIGN_HANDLER = "init";
	static final String SIGN_HANDLER_DESC = "(Ljava/lang/String;"
			+ "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)"
			+ "Lnet/minecraft/resources/ResourceLocation;";
	static final String SIGN_CTOR = "(Lnet/minecraft/world/level/block/entity/SignBlockEntity;ZZ)V";
	static final String SIGN_CTOR_SELECTOR = "<init>" + SIGN_CTOR;
	static final String YARN_OF_VANILLA =
			"Lnet/minecraft/util/Identifier;ofVanilla(Ljava/lang/String;)Lnet/minecraft/util/Identifier;";
	static final String MOJ_WITH_DEFAULT = "L" + LOCATION
			+ ";withDefaultNamespace(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;";
	static final String MOJ_PARSE = "L" + LOCATION
			+ ";parse(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;";
	static final String MOJ_WITH_PREFIX = "L" + LOCATION
			+ ";withPrefix(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;";

	private FabricObjectBuilderMixinAdapter() {
	}

	/** @return 1 when a handler was dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.methods == null) return 0;
		if (TRADE_MIXIN.equals(mixin.name)) return dropVanillaCheck(mixin, targets);
		if (SIGN_MIXIN.equals(mixin.name)) return dropScreenRewrite(mixin, targets);
		return 0;
	}

	private static int dropVanillaCheck(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode host = targets.apply(TRADE_TARGET);
		if (host == null || host.methods == null) return 0;
		MethodNode ctor = method(host, "<init>", TRADE_CTOR);
		MethodNode getOffer = method(host, "getOffer", TRADE_GET_OFFER);
		if (ctor == null || getOffer == null) return 0;

		// Proof on the host: the merged class has no DefaultedRegistry.stream() call anywhere (the constructor
		// that Fabric's redirect targeted no longer scans the registry), while getOffer still news MerchantOffer.
		for (MethodNode m : host.methods) {
			if (m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof MethodInsnNode call
						&& spawned(call).equals(MOJ_REGISTRY_STREAM)) {
					return 0;
				}
			}
		}
		boolean offersMerchantOffer = false;
		for (AbstractInsnNode insn : getOffer.instructions) {
			if (insn instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW && MERCHANT_OFFER.equals(t.desc)) {
				offersMerchantOffer = true;
			}
		}
		if (!offersMerchantOffer) return 0;

		MethodNode handler = method(mixin, TRADE_HANDLER, TRADE_HANDLER_DESC);
		if (handler == null) return 0;
		AnnotationNode redirect = uniqueAnnotation(handler, REDIRECT);
		if (redirect == null) return 0;
		if (!MixinFit.stringList(MixinFit.value(redirect, "method")).equals(List.of("<init>"))) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(redirect);
		if (ats.size() != 1 || !atInvoke(ats.getFirst())) return 0;
		Object target = MixinFit.value(ats.getFirst(), "target");
		String spelled = target instanceof String s ? s : null;
		String answered = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_REGISTRY_STREAM);
		if (!YARN_REGISTRY_STREAM.equals(spelled) && !MOJ_REGISTRY_STREAM.equals(spelled)
				&& (answered == null || !answered.equals(spelled))) {
			return 0;
		}
		if (calledElsewhere(mixin, handler)) return 0;

		mixin.methods.remove(handler);
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": disableVanillaCheck dropped - the merged EmeraldsForVillagerTypeItem(int, int, int, Map) "
				+ "constructor only stores its four fields and runs no DefaultedRegistry.stream() scan, so the "
				+ "redirect's call is gone and every trade map Fabric's empty stream would have allowed is already "
				+ "accepted by this base (failOnNullItem's new MerchantOffer anchor still attaches)");
		return 1;
	}

	private static int dropScreenRewrite(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode host = targets.apply(SIGN_TARGET);
		if (host == null || host.methods == null) return 0;
		MethodNode ctor = method(host, "<init>", SIGN_CTOR);
		if (ctor == null) return 0;

		// Proof on the host: the merged constructor builds the texture through parse(...).withPrefix(...) and no
		// longer calls withDefaultNamespace, which is what Fabric's wrap anchored on.
		int withDefault = 0;
		int parse = 0;
		int withPrefix = 0;
		int parseAt = -1;
		int withPrefixAt = -1;
		int index = 0;
		for (AbstractInsnNode insn : ctor.instructions) {
			if (insn instanceof MethodInsnNode call) {
				String spelled = spawned(call);
				if (MOJ_WITH_DEFAULT.equals(spelled)) withDefault++;
				else if (MOJ_PARSE.equals(spelled)) {
					parse++;
					parseAt = index;
				} else if (MOJ_WITH_PREFIX.equals(spelled)) {
					withPrefix++;
					withPrefixAt = index;
				}
			}
			index++;
		}
		if (withDefault != 0 || parse != 1 || withPrefix != 1 || parseAt >= withPrefixAt) return 0;

		MethodNode handler = method(mixin, SIGN_HANDLER, SIGN_HANDLER_DESC);
		if (handler == null) return 0;
		AnnotationNode wrap = uniqueAnnotation(handler, WRAP_OPERATION);
		if (wrap == null) return 0;
		if (!MixinFit.stringList(MixinFit.value(wrap, "method")).equals(List.of(SIGN_CTOR_SELECTOR))) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(wrap);
		if (ats.size() != 1 || !atInvoke(ats.getFirst())) return 0;
		Object target = MixinFit.value(ats.getFirst(), "target");
		String spelled = target instanceof String s ? s : null;
		String answered = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_OF_VANILLA);
		if (!YARN_OF_VANILLA.equals(spelled) && !MOJ_WITH_DEFAULT.equals(spelled)
				&& (answered == null || !answered.equals(spelled))) {
			return 0;
		}
		if (calledElsewhere(mixin, handler)) return 0;

		mixin.methods.remove(handler);
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": init dropped - the merged HangingSignEditScreen(SignBlockEntity, boolean, boolean) constructor "
				+ "already does ResourceLocation.parse(woodType.name() + \".png\").withPrefix("
				+ "\"textures/gui/hanging_signs/\"), which yields minecraft:textures/gui/hanging_signs/<name>.png for "
				+ "a plain wood type and splits a namespaced mod:name into mod:textures/gui/hanging_signs/<name>.png, "
				+ "the same id Fabric's rewrite produced");
		return 1;
	}

	private static String spawned(MethodInsnNode call) {
		return "L" + call.owner + ";" + call.name + call.desc;
	}

	private static boolean atInvoke(AnnotationNode at) {
		return "INVOKE".equals(MixinFit.asString(MixinFit.value(at, "value")))
				&& MixinFit.value(at, "ordinal") == null;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode m : owner.methods) {
			if (name.equals(m.name) && desc.equals(m.desc)) return m;
		}
		return null;
	}

	private static AnnotationNode uniqueAnnotation(MethodNode handler, String descriptor) {
		AnnotationNode found = null;
		int count = 0;
		if (handler.visibleAnnotations != null) {
			for (AnnotationNode a : handler.visibleAnnotations) {
				if (descriptor.equals(a.desc)) {
					found = a;
					count++;
				}
			}
		}
		if (handler.invisibleAnnotations != null) {
			for (AnnotationNode a : handler.invisibleAnnotations) {
				if (descriptor.equals(a.desc)) count++;
			}
		}
		return count == 1 ? found : null;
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

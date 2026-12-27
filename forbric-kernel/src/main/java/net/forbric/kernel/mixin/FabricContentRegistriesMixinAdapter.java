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
 * Drops fabric-content-registries-v0's two stale fuel redirects on the merged 1.21.1 base.
 *
 * <p>The remapped guest jar's {@code AbstractFurnaceBlockEntityMixin} carries three handlers:
 * {@code fuelTimeMapHook} ({@code @Inject} at RETURN of the remapped {@code getFuel()}), and two
 * {@code @Redirect}s that send a {@code createFuelTimeMap()}/{@code getFuel()} call inside
 * {@code isFuel} and {@code getBurnDuration} to {@code FuelRegistryImpl.getFuelTimes()}. On the
 * merged base (measured with {@code javap -p -c}) {@code isFuel(ItemStack)} and
 * {@code getBurnDuration(ItemStack)} no longer call {@code getFuel()} at all: both call
 * {@code ForgeHooks.getBurnTime(ItemStack, RecipeType)}. The two redirect anchors therefore do
 * not exist (3/5 anchors resolve, leaving the mod partially applied), while the first handler
 * still binds and enriches the {@code getFuel()} map with {@code FuelRegistry.INSTANCE} before
 * Forge copies it into its burn table. The redirects are redundant as well as unattachable, so
 * only those two handlers are removed; {@code fuelTimeMapHook} is kept.
 *
 * <p>Each drop checks the merged host first: {@code getFuel()}, {@code isFuel(ItemStack)} and
 * {@code getBurnDuration(ItemStack)} exist, neither of the latter two calls
 * {@code AbstractFurnaceBlockEntity.getFuel()}, and both call
 * {@code ForgeHooks.getBurnTime(ItemStack, RecipeType)}. It then confirms both handler bodies are
 * the measured {@code FuelRegistryImpl.getFuelTimes()} calls, that their {@code @Redirect}s target
 * the old {@code createFuelTimeMap()}/{@code getFuel()} call, that {@code fuelTimeMapHook} still
 * injects into {@code getFuel}/{@code createFuelTimeMap}, and that no other mixin method calls
 * them. {@code -Dforbric.fabricContentRegistries=off} leaves the mixin as fabric-api wrote it.
 */
public final class FabricContentRegistriesMixinAdapter {
	/** {@code off} leaves the handlers in place. */
	public static final String PROPERTY = "forbric.fabricContentRegistries";

	static final String MIXIN = "net/fabricmc/fabric/mixin/content/registry/"
			+ "AbstractFurnaceBlockEntityMixin";
	static final String HOST = "net/minecraft/world/level/block/entity/AbstractFurnaceBlockEntity";
	static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	static final String FUEL_TIMES =
			"Lnet/fabricmc/fabric/impl/content/registry/FuelRegistryImpl;getFuelTimes()Ljava/util/Map;";
	static final String FORGE_BURN = "Lnet/minecraftforge/common/ForgeHooks;getBurnTime("
			+ "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/crafting/RecipeType;)I";
	static final String GET_FUEL = "L" + HOST + ";getFuel()Ljava/util/Map;";
	static final String OLD_FUEL_MAP = "Lnet/minecraft/block/entity/AbstractFurnaceBlockEntity;"
			+ "createFuelTimeMap()Ljava/util/Map;";
	static final String ITEM_STACK = "Lnet/minecraft/world/item/ItemStack;";
	static final String MAP_DESC = "()Ljava/util/Map;";

	static final String FUEL_HOOK = "fuelTimeMapHook";
	static final String FUEL_HOOK_DESC =
			"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V";
	static final String CAN_REDIRECT = "canUseAsFuelRedirect";
	static final String BURN_REDIRECT = "getFuelTimeRedirect";

	private FabricContentRegistriesMixinAdapter() {
	}

	/** @return 1 when both stale handlers were dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.methods == null) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;

		ClassNode host = targets.apply(HOST);
		if (host == null || host.methods == null) return 0;
		MethodNode getFuel = method(host, "getFuel", MAP_DESC);
		MethodNode isFuel = method(host, "isFuel", "(" + ITEM_STACK + ")Z");
		MethodNode burnDuration = method(host, "getBurnDuration", "(" + ITEM_STACK + ")I");
		if (getFuel == null || isFuel == null || burnDuration == null) return 0;

		// Proof on the host: isFuel/getBurnDuration no longer call getFuel() and both go through
		// ForgeHooks.getBurnTime, which reads the burn table built from getFuel().
		if (countCalls(getFuel, GET_FUEL) != 0 || countCalls(isFuel, GET_FUEL) != 0
				|| countCalls(burnDuration, GET_FUEL) != 0) {
			return 0;
		}
		if (countCalls(isFuel, FORGE_BURN) == 0 || countCalls(burnDuration, FORGE_BURN) == 0) return 0;

		MethodNode hook = method(mixin, FUEL_HOOK, FUEL_HOOK_DESC);
		if (hook == null || uniqueAnnotation(hook, INJECT) == null) return 0;
		List<String> hookMethods = MixinFit.stringList(
				MixinFit.value(uniqueAnnotation(hook, INJECT), "method"));
		if (!hasSelector(hookMethods, "getFuel") && !hasSelector(hookMethods, "createFuelTimeMap")) {
			return 0;
		}

		MethodNode can = method(mixin, CAN_REDIRECT, MAP_DESC);
		MethodNode burn = method(mixin, BURN_REDIRECT, MAP_DESC);
		if (can == null || burn == null) return 0;
		if (!isStaleRedirect(mixin, can, "isFuel", "canUseAsFuel")
				|| !isStaleRedirect(mixin, burn, "getBurnDuration", "getFuelTime")) {
			return 0;
		}
		if (countCalls(can, FUEL_TIMES) != 1 || countCalls(burn, FUEL_TIMES) != 1) return 0;
		if (calledElsewhere(mixin, can) || calledElsewhere(mixin, burn)) return 0;

		mixin.methods.remove(can);
		mixin.methods.remove(burn);
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": canUseAsFuelRedirect and getFuelTimeRedirect dropped - the merged "
				+ "AbstractFurnaceBlockEntity.isFuel(ItemStack) and getBurnDuration(ItemStack) call "
				+ "ForgeHooks.getBurnTime(ItemStack, RecipeType) instead of getFuel(), which reads the "
				+ "Fabric-enriched fuel map; fuelTimeMapHook still applies FuelRegistry.INSTANCE to getFuel()");
		return 1;
	}

	private static boolean isStaleRedirect(ClassNode mixin, MethodNode handler, String mappedMethod,
			String yarnMethod) {
		AnnotationNode redirect = uniqueAnnotation(handler, REDIRECT);
		if (redirect == null) return false;
		List<String> methods = MixinFit.stringList(MixinFit.value(redirect, "method"));
		if (!hasSelector(methods, mappedMethod) && !hasSelector(methods, yarnMethod)) return false;
		List<AnnotationNode> ats = MixinFit.atNodes(redirect);
		if (ats.size() != 1) return false;
		AnnotationNode at = ats.getFirst();
		if (!"INVOKE".equals(MixinFit.asString(MixinFit.value(at, "value")))
				|| MixinFit.value(at, "ordinal") != null) {
			return false;
		}
		String target = MixinFit.asString(MixinFit.value(at, "target"));
		return GET_FUEL.equals(target) || OLD_FUEL_MAP.equals(target);
	}

	private static boolean hasSelector(List<String> methods, String name) {
		for (String method : methods) {
			if (method.equals(name) || method.startsWith(name + "(")) return true;
		}
		return false;
	}

	private static int countCalls(MethodNode method, String target) {
		int count = 0;
		if (method.instructions == null) return 0;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof MethodInsnNode call
					&& ("L" + call.owner + ";" + call.name + call.desc).equals(target)) {
				count++;
			}
		}
		return count;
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

package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Exercises the Fabric furnace mixin drop against synthetic merged-host and mixin shapes. */
@ResourceLock("system-properties")
class FabricContentRegistriesMixinAdapterTest {
	private static final String HOST = "net/minecraft/world/level/block/entity/AbstractFurnaceBlockEntity";
	private static final String MIXIN = "net/fabricmc/fabric/mixin/content/registry/AbstractFurnaceBlockEntityMixin";
	private static final String ITEM_STACK = "Lnet/minecraft/world/item/ItemStack;";
	private static final String MAP_DESC = "()Ljava/util/Map;";
	private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";
	private static final String EITHER_ITEM = "Lcom/mojang/datafixers/util/Either;";
	private static final String ITEM = "Lnet/minecraft/world/item/Item;";
	private static final String FUEL_TIMES = "Lnet/fabricmc/fabric/impl/content/registry/FuelRegistryImpl;getFuelTimes()Ljava/util/Map;";
	private static final String FORGE_BURN = "Lnet/minecraftforge/common/ForgeHooks;getBurnTime(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/crafting/RecipeType;)I";
	private static final String GET_FUEL = "L" + HOST + ";getFuel()Ljava/util/Map;";
	private static final String OLD_FUEL_MAP = "Lnet/minecraft/block/entity/AbstractFurnaceBlockEntity;createFuelTimeMap()Ljava/util/Map;";

	@AfterEach void reset() { System.clearProperty(FabricContentRegistriesMixinAdapter.PROPERTY); }

	@Test void theMeasuredOneTwentyOneShapeDropsOnlyTheTwoStaleRedirects() {
		ClassNode mixin = mixin();
		assertEquals(1, FabricContentRegistriesMixinAdapter.adapt(mixin, host()::get));
		assertNotNull(method(mixin, "fuelTimeMapHook"));
		assertNull(method(mixin, "canUseAsFuelRedirect"));
		assertNull(method(mixin, "getFuelTimeRedirect"));
		assertEquals(0, FabricContentRegistriesMixinAdapter.adapt(mixin, host()::get));
		assertEquals(1, mixin.methods.size());
	}

	@Test void theYarnSpellingAndTargetAreAlsoAccepted() {
		ClassNode mixin = mixin();
		annotation(method(mixin, "canUseAsFuelRedirect"), REDIRECT).values.clear();
		link(annotation(method(mixin, "canUseAsFuelRedirect"), REDIRECT), "method",
				List.of("canUseAsFuel"));
		link(annotation(method(mixin, "canUseAsFuelRedirect"), REDIRECT), "at",
				List.of(at("INVOKE", OLD_FUEL_MAP)));
		assertEquals(1, FabricContentRegistriesMixinAdapter.adapt(mixin, host()::get));
	}

	@Test void aHostThatStillCallsGetFuelFromIsFuelIsRefused() {
		ClassNode mixin = mixin();
		java.util.Map<String, ClassNode> hosts = host();
		MethodNode isFuel = method(hosts.get(HOST), "isFuel");
		isFuel.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, HOST, "getFuel", "()Ljava/util/Map;", false));
		assertEquals(0, FabricContentRegistriesMixinAdapter.adapt(mixin, hosts::get));
		assertNotNull(method(mixin, "canUseAsFuelRedirect"));
		assertNotNull(method(mixin, "getFuelTimeRedirect"));
	}

	@Test void aHostWithoutForgeHooksGetBurnTimeIsRefused() {
		ClassNode mixin = mixin();
		java.util.Map<String, ClassNode> hosts = host();
		MethodNode burn = method(hosts.get(HOST), "getBurnDuration");
		for (int i = burn.instructions.size() - 1; i >= 0; i--) {
			if (burn.instructions.get(i) instanceof MethodInsnNode call && call.name.equals("getBurnTime")) {
				burn.instructions.remove(burn.instructions.get(i));
			}
		}
		assertEquals(0, FabricContentRegistriesMixinAdapter.adapt(mixin, hosts::get));
	}

	@Test void aMissingHookOrAMovedRedirectTargetIsRefused() {
		ClassNode mixin = mixin();
		mixin.methods.remove(method(mixin, "fuelTimeMapHook"));
		assertEquals(0, FabricContentRegistriesMixinAdapter.adapt(mixin, host()::get));

		mixin = mixin();
		AnnotationNode redirect = annotation(method(mixin, "getFuelTimeRedirect"), REDIRECT);
		redirect.values.clear();
		link(redirect, "method", List.of("getBurnDuration(Lnet/minecraft/world/item/ItemStack;)I"));
		link(redirect, "at", List.of(at("INVOKE", "Lnet/minecraft/block/entity/AbstractFurnaceBlockEntity;buildFuels()V")));
		assertEquals(0, FabricContentRegistriesMixinAdapter.adapt(mixin, host()::get));
	}

	@Test void aHandlerCalledFromAnotherMethodOrWithThePropertyOffIsRefused() {
		ClassNode mixin = mixin();
		MethodNode hook = method(mixin, "fuelTimeMapHook");
		hook.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, MIXIN, "canUseAsFuelRedirect", "()Ljava/util/Map;", false));
		assertEquals(0, FabricContentRegistriesMixinAdapter.adapt(mixin, host()::get));

		System.setProperty(FabricContentRegistriesMixinAdapter.PROPERTY, "off");
		assertEquals(0, FabricContentRegistriesMixinAdapter.adapt(mixin(), host()::get));
	}

	private static ClassNode mixin() {
		ClassNode mixin = new ClassNode();
		mixin.name = MIXIN;
		MethodNode hook = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "fuelTimeMapHook",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V", null, null);
		hook.instructions.add(new InsnNode(Opcodes.RETURN));
		hook.visibleAnnotations = new ArrayList<>(List.of(inject()));
		mixin.methods.add(hook);

		MethodNode can = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "canUseAsFuelRedirect", MAP_DESC, null, null);
		can.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
				"net/fabricmc/fabric/impl/content/registry/FuelRegistryImpl", "getFuelTimes", MAP_DESC, false));
		can.instructions.add(new InsnNode(Opcodes.ARETURN));
		can.visibleAnnotations = new ArrayList<>(List.of(redirect("isFuel(Lnet/minecraft/world/item/ItemStack;)Z")));
		mixin.methods.add(can);

		MethodNode burn = new MethodNode(Opcodes.ACC_PRIVATE, "getFuelTimeRedirect", MAP_DESC, null, null);
		burn.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
				"net/fabricmc/fabric/impl/content/registry/FuelRegistryImpl", "getFuelTimes", MAP_DESC, false));
		burn.instructions.add(new InsnNode(Opcodes.ARETURN));
		burn.visibleAnnotations = new ArrayList<>(List.of(redirect("getBurnDuration(Lnet/minecraft/world/item/ItemStack;)I")));
		mixin.methods.add(burn);
		return mixin;
	}

	private static AnnotationNode inject() {
		AnnotationNode inject = new AnnotationNode(INJECT);
		link(inject, "method", List.of("getFuel()Ljava/util/Map;"));
		link(inject, "at", List.of(at("RETURN", null)));
		return inject;
	}

	private static AnnotationNode redirect(String method) {
		AnnotationNode redirect = new AnnotationNode(REDIRECT);
		link(redirect, "method", List.of(method));
		link(redirect, "at", List.of(at("INVOKE", GET_FUEL)));
		return redirect;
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

	private static java.util.Map<String, ClassNode> host() {
		ClassNode host = new ClassNode();
		host.name = HOST;
		MethodNode getFuel = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getFuel", MAP_DESC, null, null);
		getFuel.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		getFuel.instructions.add(new InsnNode(Opcodes.ARETURN));
		host.methods.add(getFuel);

		MethodNode isFuel = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "isFuel", "(" + ITEM_STACK + ")Z", null, null);
		isFuel.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/minecraftforge/common/ForgeHooks", "getBurnTime",
				"(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/crafting/RecipeType;)I", false));
		isFuel.instructions.add(new InsnNode(Opcodes.IRETURN));
		host.methods.add(isFuel);

		MethodNode burn = new MethodNode(Opcodes.ACC_PROTECTED, "getBurnDuration", "(" + ITEM_STACK + ")I", null, null);
		burn.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/minecraftforge/common/ForgeHooks", "getBurnTime",
				"(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/crafting/RecipeType;)I", false));
		burn.instructions.add(new InsnNode(Opcodes.IRETURN));
		host.methods.add(burn);

		java.util.Map<String, ClassNode> hosts = new java.util.HashMap<>();
		hosts.put(HOST, host);
		return hosts;
	}

	private static MethodNode method(ClassNode owner, String name) {
		for (MethodNode m : owner.methods) if (name.equals(m.name)) return m;
		return null;
	}
}

/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import java.util.function.Predicate;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Hands the datapack {@code Resource} to the consumer {@code RegistryDataLoader.loadElementFromResource} passes to
 * {@code Optional.ifPresentOrElse}, so fabric-item-api-v1's enchantment modify hook runs on the merged 1.21.1 base.
 *
 * <p>Measured on the 1.21.1 merged base ({@code javap -p -c} of {@code RegistryDataLoader.
 * loadElementFromResource(WritableRegistry, Decoder, RegistryOps, ResourceKey, Resource, RegistrationInfo)V}):
 * offset 47 {@code aload 10} (Optional), 49 {@code aload_0} (registry), 50 {@code aload_3} (key), 51 {@code aload 5}
 * (RegistrationInfo), 53 {@code invokedynamic accept:(WritableRegistry, ResourceKey, RegistrationInfo)Consumer}, then
 * 58 {@code aload_3} / 59 {@code invokedynamic run:(ResourceKey)Runnable} and 64 {@code Optional.ifPresentOrElse}.
 * The method has no {@code MutableRegistry.add}/{@code WritableRegistry.register} call of its own — the registration
 * is {@code lambda$loadElementFromResource$13(WritableRegistry, ResourceKey, RegistrationInfo, Object)} — and the
 * consumer capture omits the {@code Resource} in slot 4 that {@code EnchantmentUtil.determineSource(Resource)}
 * needs, so fabric-item-api-v1's {@code RegistryLoaderMixin.enchantmentKey} {@code @WrapOperation} resolves nowhere
 * and its handler is dropped by {@code FabricItemRegistryLoaderMixinAdapter}.
 *
 * <p>This transformer inserts {@code aload 4} before that {@code invokedynamic} and replaces it with
 * {@code invokestatic KernelFabricEnchantments.lookupConsumer(Object, Object, Object, Object)Consumer}; the
 * consumer applies Fabric's hook and then calls the registry's own {@code register}.
 *
 * <p>{@code -Dforbric.fabricEnchantmentRegistry=off} leaves the class as the merged base built it.
 */
public final class FabricEnchantmentRegistryTransformer implements ClassTransformer {
	/** {@code off} leaves {@code RegistryDataLoader} as the merged base built it. */
	public static final String PROPERTY = "forbric.fabricEnchantmentRegistry";
	public static final String LOADER = "net/minecraft/resources/RegistryDataLoader";
	public static final String API = "net/fabricmc/fabric/api/item/v1/EnchantmentEvents";
	public static final String HELPER = "net/forbric/kernel/runtime/KernelFabricEnchantments";
	public static final String LOAD_DESC = "(Lnet/minecraft/core/WritableRegistry;"
			+ "Lcom/mojang/serialization/Decoder;"
			+ "Lnet/minecraft/resources/RegistryOps;"
			+ "Lnet/minecraft/resources/ResourceKey;"
			+ "Lnet/minecraft/server/packs/resources/Resource;"
			+ "Lnet/minecraft/core/RegistrationInfo;)V";
	public static final String CONSUMER_CAPTURE = "(Lnet/minecraft/core/WritableRegistry;"
			+ "Lnet/minecraft/resources/ResourceKey;"
			+ "Lnet/minecraft/core/RegistrationInfo;)Ljava/util/function/Consumer;";
	public static final String LOOKUP_DESC = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
			+ "Ljava/util/function/Consumer;";
	public static final String YARN_ADD = "Lnet/minecraft/registry/MutableRegistry;add("
			+ "Lnet/minecraft/registry/RegistryKey;Ljava/lang/Object;"
			+ "Lnet/minecraft/registry/entry/RegistryEntryInfo;)Lnet/minecraft/registry/entry/RegistryEntry$Reference;";
	public static final String MOJ_ADD = "Lnet/minecraft/core/WritableRegistry;register("
			+ "Lnet/minecraft/resources/ResourceKey;Ljava/lang/Object;"
			+ "Lnet/minecraft/core/RegistrationInfo;)Lnet/minecraft/core/Holder$Reference;";

	private final Predicate<String> present;

	public FabricEnchantmentRegistryTransformer(Predicate<String> present) {
		this.present = present;
	}

	private boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on")) && present.test(API)
				&& present.test(LOADER);
	}

	@Override
	public String name() {
		return "forbric-fabric-enchantment-registry";
	}

	@Override
	public AnchorSet anchors() {
		if (!enabled()) return AnchorSet.scanned("Fabric item API absent or adapter explicitly disabled");
		return AnchorSet.of(new AnchorSet.Anchor(LOADER.replace('/', '.'), AnchorSet.Severity.REQUIRED,
				"RegistryDataLoader.loadElementFromResource's consumer must carry the Resource so Fabric's "
						+ "enchantment modify hook can classify the pack source"));
	}

	@Override
	public byte[] transform(String name, byte[] bytes, TransformContext context) {
		if (bytes == null || !enabled() || !LOADER.replace('/', '.').equals(name)) return bytes;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		MethodNode load = null;
		for (MethodNode m : node.methods) {
			if ("loadElementFromResource".equals(m.name) && LOAD_DESC.equals(m.desc)) {
				load = m;
				break;
			}
		}
		if (load == null) return bytes;

		InvokeDynamicInsnNode accept = null;
		int accepts = 0;
		int registerCalls = 0;
		for (AbstractInsnNode insn : load.instructions) {
			if (insn instanceof InvokeDynamicInsnNode indy && "accept".equals(indy.name)
					&& CONSUMER_CAPTURE.equals(indy.desc)) {
				accept = indy;
				accepts++;
			}
			if (insn instanceof MethodInsnNode call) {
				String spelled = "L" + call.owner + ";" + call.name + call.desc;
				if (YARN_ADD.equals(spelled) || MOJ_ADD.equals(spelled)) registerCalls++;
			}
		}
		if (accepts != 1 || registerCalls != 0) return bytes;

		// The consumer capture is (registry slot 0, key slot 3, info slot 5); prove that order before adding slot 4.
		AbstractInsnNode infoLoad = previousOpcode(accept);
		AbstractInsnNode keyLoad = previousOpcode(infoLoad);
		AbstractInsnNode registryLoad = previousOpcode(keyLoad);
		if (!isLoad(infoLoad, 5) || !isLoad(keyLoad, 3) || !isLoad(registryLoad, 0)) return bytes;

		load.instructions.insertBefore(accept, new VarInsnNode(Opcodes.ALOAD, 4));
		load.instructions.set(accept,
				new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "lookupConsumer", LOOKUP_DESC, false));
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		ForbricLog.info("[Forbric/MergedBaseCompat] RegistryDataLoader.loadElementFromResource's registry consumer "
				+ "now captures the datapack Resource through KernelFabricEnchantments.lookupConsumer, so Fabric's "
				+ "EnchantmentEvents.MODIFY hook runs (the MutableRegistry.add call fabric-item-api-v1 wrapped is "
				+ "not on this base)");
		return writer.toByteArray();
	}

	private static boolean isLoad(AbstractInsnNode insn, int slot) {
		return insn instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == slot;
	}

	private static AbstractInsnNode previousOpcode(AbstractInsnNode node) {
		if (node == null) return null;
		AbstractInsnNode prev = node.getPrevious();
		while (prev != null && prev.getOpcode() < 0) prev = prev.getPrevious();
		return prev;
	}
}

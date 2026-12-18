/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Repairs fabric-data-generation-api-v1's two remaining mixins on the 1.21.1 merged base.
 *
 * <p>Measured against the remapped guest jar ({@code fabric-data-generation-api-v1-0.116.17.jar}) and the merged
 * {@code TagsProvider} / recipe builders ({@code javap -p -c}):
 * <ul>
 * <li>{@code TagProviderMixin} names {@code method=["lambda$run$5"]} in both handlers. The byte merge kept
 * NeoForge's five-argument instance {@code lambda$run$5(Predicate,Predicate,CachedOutput,CombinedData,Map$Entry)}
 * (the one that calls {@code DataProvider.saveStable} and {@code new TagFile(List,boolean,List)}) beside
 * MinecraftForge's static three-argument {@code lambda$run$5(Predicate,Predicate,TagEntry)Z}. A bare selector bound
 * the static one, so Mixin refused the non-static callbacks with {@code InvalidInjectionException: non-static
 * callback method net/minecraft/data/tags/TagsProvider::addRemove targets a static method}. The handlers are pinned
 * to the five-argument method by full descriptor, and their {@code @At} targets are rewritten from the Yarn
 * {@code DataProvider.writeCodecToPath} / two-argument {@code TagFile.<init>} to the mojmap {@code saveStable} and
 * three-argument {@code TagFile.<init>(List,boolean,List)} — the argument index (3 and 1) still names the same
 * parameters.
 * <li>{@code AllCraftingRecipeJsonBuildersMixin} selects {@code offerTo(RecipeExporter,Identifier)V}, a Yarn
 * spelling the merged base no longer has ({@code offerTo} was renamed to {@code save(RecipeOutput,ResourceLocation)V}
 * in every target builder). The refmap already carries that answer, so the selector is rewritten to it after
 * checking that all four targets declare the method. This adapter also runs in the guest-mixin judgment pass
 * ({@link #asLoaded}), so the mixin is not auto-suppressed as UNFIT before the weave-time pass can repair it.
 * </ul>
 *
 * <p>{@code -Dforbric.fabricDataGen=off} leaves the mixins as fabric-api wrote them.
 */
public final class FabricDataGenMixinAdapter {
	/** {@code off} leaves the handlers as they are. */
	public static final String PROPERTY = "forbric.fabricDataGen";

	static final String TAG_MIXIN = "net/fabricmc/fabric/mixin/datagen/TagProviderMixin";
	static final String CRAFTING_MIXIN = "net/fabricmc/fabric/mixin/datagen/recipe/AllCraftingRecipeJsonBuildersMixin";
	static final String TAGS_PROVIDER = "net/minecraft/data/tags/TagsProvider";

	static final String TAG_HANDLER_ADD_REMOVE = "(Ljava/lang/Object;Lnet/minecraft/tags/TagBuilder;)Ljava/lang/Object;";
	static final String TAG_HANDLER_ADD_REPLACED = "(ZLnet/minecraft/tags/TagBuilder;)Z";
	static final String CRAFTING_HANDLER_DESC =
			"(Lnet/minecraft/resources/ResourceLocation;Lnet/minecraft/data/recipes/RecipeOutput;)Lnet/minecraft/resources/ResourceLocation;";

	static final String OLD_LAMBDA_SELECTOR = "lambda$run$5";
	/** The surviving (MinecraftForge-run) five-argument lambda; the NeoForge-named duplicate is pruned as orphaned. */
	static final String LIVE_LAMBDA_SELECTOR = "lambda$run$6";
	static final String TAG_LAMBDA_DESC =
			"(Ljava/util/function/Predicate;Ljava/util/function/Predicate;Lnet/minecraft/data/CachedOutput;"
					+ "Lnet/minecraft/data/tags/TagsProvider$1CombinedData;Ljava/util/Map$Entry;)"
					+ "Ljava/util/concurrent/CompletableFuture;";
	static final String TAG_LAMBDA_SELECTOR = "lambda$run$5" + TAG_LAMBDA_DESC;
	static final String STATIC_TAG_LAMBDA_DESC =
			"(Ljava/util/function/Predicate;Ljava/util/function/Predicate;Lnet/minecraft/tags/TagEntry;)Z";

	static final String SAVE_STABLE_DESC =
			"(Lnet/minecraft/data/CachedOutput;Lnet/minecraft/core/HolderLookup$Provider;"
					+ "Lcom/mojang/serialization/Codec;Ljava/lang/Object;Ljava/nio/file/Path;)"
					+ "Ljava/util/concurrent/CompletableFuture;";
	static final String TAG_FILE_CTOR_DESC = "(Ljava/util/List;ZLjava/util/List;)V";

	static final String YARN_WRITE =
			"Lnet/minecraft/data/DataProvider;writeCodecToPath(Lnet/minecraft/data/DataWriter;"
					+ "Lnet/minecraft/registry/RegistryWrapper$WrapperLookup;Lcom/mojang/serialization/Codec;"
					+ "Ljava/lang/Object;Ljava/nio/file/Path;)Ljava/util/concurrent/CompletableFuture;";
	static final String MOJMAP_WRITE =
			"Lnet/minecraft/data/DataProvider;saveStable(Lnet/minecraft/data/CachedOutput;"
					+ "Lnet/minecraft/core/HolderLookup$Provider;Lcom/mojang/serialization/Codec;"
					+ "Ljava/lang/Object;Ljava/nio/file/Path;)Ljava/util/concurrent/CompletableFuture;";
	static final String YARN_TAG_FILE = "Lnet/minecraft/registry/tag/TagFile;<init>(Ljava/util/List;Z)V";
	static final String MOJMAP_TAG_FILE = "Lnet/minecraft/tags/TagFile;<init>(Ljava/util/List;ZLjava/util/List;)V";

	static final String CRAFTING_OLD =
			"offerTo(Lnet/minecraft/data/server/recipe/RecipeExporter;Lnet/minecraft/util/Identifier;)V";
	static final String CRAFTING_NEW =
			"save(Lnet/minecraft/data/recipes/RecipeOutput;Lnet/minecraft/resources/ResourceLocation;)V";
	static final String CRAFTING_NEW_DESC =
			"(Lnet/minecraft/data/recipes/RecipeOutput;Lnet/minecraft/resources/ResourceLocation;)V";

	private static final Map<String, String> TAG_AT_TARGETS = tagAtTargets();

	private FabricDataGenMixinAdapter() {
	}

	private static Map<String, String> tagAtTargets() {
		Map<String, String> map = new LinkedHashMap<>();
		map.put(YARN_WRITE, MOJMAP_WRITE);
		map.put(YARN_TAG_FILE, MOJMAP_TAG_FILE);
		return map;
	}

	/** @return the number of handlers whose selector or anchor spelling was rewritten, 0 when nothing matched */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.methods == null) return 0;
		if (TAG_MIXIN.equals(mixin.name)) return adaptTagProvider(mixin, targets);
		if (CRAFTING_MIXIN.equals(mixin.name)) return adaptAllCrafting(mixin, targets);
		return 0;
	}

	/**
	 * The same rewrite over guest bytes for the judgment pass, whose target lookup goes through the loader's resource
	 * view instead of the merged ClassNode cache.
	 */
	static byte[] asLoaded(byte[] bytes, Function<String, byte[]> resource) {
		if (bytes == null) return null;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		boolean changed = adapt(node, name -> {
			byte[] base = resource.apply(name + ".class");
			if (base == null) return null;
			ClassNode read = new ClassNode();
			new ClassReader(base).accept(read, 0);
			return read;
		}) > 0;
		if (!changed) return bytes;
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	private static int adaptTagProvider(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode host = targets.apply(TAGS_PROVIDER);
		if (host == null || host.methods == null) return 0;
		// The byte merge kept MinecraftForge's run() chain: its live five-argument lambda is lambda$run$6, and
		// DuplicateLambdaPruneInjector drops the orphaned NeoForge-named lambda$run$5(5 args) before Mixin sees
		// the class. Prefer that live name; on an unpruned class (judgment fixtures) it is still the one that
		// survived in the runtime host, so anchoring at it is what the game actually executes.
		MethodNode lambda = method(host, LIVE_LAMBDA_SELECTOR, TAG_LAMBDA_DESC);
		if (lambda == null) lambda = uniqueTagLambda(host);
		if (lambda == null) return 0;
		if (countCalls(lambda, "net/minecraft/data/DataProvider", "saveStable", SAVE_STABLE_DESC) != 1
				|| countCalls(lambda, "net/minecraft/tags/TagFile", "<init>", TAG_FILE_CTOR_DESC) != 1) {
			return 0;
		}
		String pinned = lambda.name + lambda.desc;
		int changed = 0;
		MethodNode addRemove = method(mixin, "addRemove", TAG_HANDLER_ADD_REMOVE);
		if (addRemove != null) {
			int result = rewrite(addRemove, mixin.name, pinned, TAG_AT_TARGETS);
			if (result < 0) return 0;
			changed += result;
		}
		MethodNode addReplaced = method(mixin, "addReplaced", TAG_HANDLER_ADD_REPLACED);
		if (addReplaced != null) {
			int result = rewrite(addReplaced, mixin.name, pinned, TAG_AT_TARGETS);
			if (result < 0) return 0;
			changed += result;
		}
		if (changed > 0) {
			ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
					+ ": lambda$run$5 pinned to TagsProvider." + lambda.name + lambda.desc + " and @At targets "
					+ "resolved to mojmap (DataProvider.saveStable / TagFile.<init>(List,boolean,List)) — the merge "
					+ "kept MinecraftForge's run() chain, whose live five-argument lambda is "
					+ lambda.name + " (the bare selector bound the static TagEntry predicate lambda$run$5)");
		}
		return changed;
	}

	/** The unique non-static five-argument tag lambda that carries the saveStable/TagFile anchors. */
	private static MethodNode uniqueTagLambda(ClassNode host) {
		MethodNode found = null;
		for (MethodNode m : host.methods) {
			if (!m.name.startsWith("lambda$run$") || !TAG_LAMBDA_DESC.equals(m.desc)) continue;
			if ((m.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) continue;
			if (countCalls(m, "net/minecraft/data/DataProvider", "saveStable", SAVE_STABLE_DESC) != 1
					|| countCalls(m, "net/minecraft/tags/TagFile", "<init>", TAG_FILE_CTOR_DESC) != 1) {
				continue;
			}
			if (found != null) return null;
			found = m;
		}
		return found;
	}

	private static int adaptAllCrafting(ClassNode mixin, Function<String, ClassNode> targets) {
		MethodNode handler = method(mixin, "modifyRecipeId", CRAFTING_HANDLER_DESC);
		if (handler == null) return 0;
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null) return 0;
		List<String> selectors = new ArrayList<>(MixinFit.stringList(MixinFit.value(injector, "method")));
		if (selectors.isEmpty()) return 0;
		String answer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, CRAFTING_OLD);
		if (answer == null) answer = CRAFTING_NEW;
		if (!CRAFTING_NEW.equals(answer)) return 0;
		List<String> owners = MixinOverloadPin.targetsOf(mixin);
		if (owners.isEmpty()) return 0;
		for (String owner : owners) {
			ClassNode target = targets.apply(owner);
			if (target == null || target.methods == null) return 0;
			if (method(target, "save", CRAFTING_NEW_DESC) == null) return 0;
		}
		boolean changed = false;
		for (int i = 0; i < selectors.size(); i++) {
			String selector = selectors.get(i);
			if (CRAFTING_OLD.equals(selector)) {
				selectors.set(i, CRAFTING_NEW);
				changed = true;
			} else if (!CRAFTING_NEW.equals(selector)) {
				return 0;
			}
		}
		if (!changed) return 0;
		set(injector, "method", new ArrayList<>(selectors));
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": method selector " + CRAFTING_OLD + " resolved through the refmap to " + CRAFTING_NEW
				+ " — the merged base's four recipe builders all declare save(RecipeOutput,ResourceLocation)V and "
				+ "none declares the Yarn offerTo");
		return 1;
	}

	/**
	 * Rewrites a handler's injector annotation in place: a {@code method} entry equal to the bare lambda name
	 * becomes its full descriptor, and every {@code @At} target is mapped from the Yarn spelling to the mojmap one
	 * (or must already be one of the mapped values, or a namespace-neutral JDK descriptor like
	 * {@code Ljava/util/List;isEmpty()Z}).
	 *
	 * @return 1 when something changed, 0 when the handler needed no change, -1 when an anchor cannot be accounted for
	 */
	private static int rewrite(MethodNode handler, String mixinName, String newSelector,
			Map<String, String> atTargets) {
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null) return 0;
		List<String> selectors = new ArrayList<>(MixinFit.stringList(MixinFit.value(injector, "method")));
		if (selectors.isEmpty()) return 0;
		boolean changed = false;
		for (int i = 0; i < selectors.size(); i++) {
			String selector = selectors.get(i);
			if (OLD_LAMBDA_SELECTOR.equals(selector)) {
				selectors.set(i, newSelector);
				changed = true;
			} else if (!newSelector.equals(selector)) {
				return -1;
			}
		}
		if (changed) set(injector, "method", new ArrayList<>(selectors));
		for (AnnotationNode at : MixinFit.atNodes(injector)) {
			Object value = MixinFit.value(at, "target");
			if (!(value instanceof String spelled) || spelled.isEmpty()) continue;
			String mapped = atTargets.get(spelled);
			if (mapped != null) {
				set(at, "target", mapped);
				changed = true;
				continue;
			}
			if (atTargets.containsValue(spelled) || spelled.startsWith("Ljava/")) continue;
			String answer = MixinCapturedLocalsShim.refmapAnswer(mixinName, spelled);
			if (answer != null && atTargets.containsValue(answer)) {
				set(at, "target", answer);
				changed = true;
				continue;
			}
			return -1;
		}
		return changed ? 1 : 0;
	}

	private static void set(AnnotationNode annotation, String key, Object value) {
		if (annotation.values == null) annotation.values = new ArrayList<>();
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			if (key.equals(annotation.values.get(i))) {
				annotation.values.set(i + 1, value);
				return;
			}
		}
		annotation.values.add(key);
		annotation.values.add(value);
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode m : owner.methods) {
			if (name.equals(m.name) && desc.equals(m.desc)) return m;
		}
		return null;
	}

	private static int countCalls(MethodNode method, String owner, String name, String desc) {
		int count = 0;
		if (method.instructions == null) return 0;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof MethodInsnNode call && owner.equals(call.owner)
					&& name.equals(call.name) && desc.equals(call.desc)) {
				count++;
			}
		}
		return count;
	}
}

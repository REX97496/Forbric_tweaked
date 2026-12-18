/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.function.Consumer;

/**
 * Runs fabric-item-api-v1's enchantment modify hook while {@code RegistryDataLoader} registers a datapack
 * enchantment on the merged 1.21.1 base.
 *
 * <h2>Measured failure</h2>
 *
 * <p>Fabric's {@code RegistryLoaderMixin.enchantmentKey} is a {@code @WrapOperation} on
 * {@code MutableRegistry.add(RegistryKey, Object, RegistryEntryInfo)} inside
 * {@code RegistryDataLoader.loadElementFromResource}. On the merged base that method has no {@code add} or
 * {@code register} call at all: it decodes the JSON, wraps the result in {@code Optional} and calls
 * {@code Optional.ifPresentOrElse(consumer, runnable)}, where the consumer is an invokedynamic capturing only
 * {@code (WritableRegistry, ResourceKey, RegistrationInfo)} (offset 53) and the actual
 * {@code WritableRegistry.register} lives in {@code lambda$loadElementFromResource$13}. The capture does not
 * include the {@code Resource} (slot 4), which {@code EnchantmentUtil.determineSource(Resource)} needs, so the
 * mixin's anchor resolves nowhere and the handler never attaches.
 *
 * <h2>What this does</h2>
 *
 * <p>{@code FabricEnchantmentRegistryTransformer} replaces that {@code invokedynamic} with a call to
 * {@link #lookupConsumer} carrying the {@code Resource} as the fourth capture, and
 * {@code FabricItemRegistryLoaderMixinAdapter} drops the now-dead handler. The returned consumer mirrors the
 * handler body: when the decoded object is an {@code Enchantment}, it asks Fabric's
 * {@code EnchantmentUtil.determineSource(resource)} and {@code EnchantmentUtil.modify(key, enchantment, source)}
 * before registering the (possibly replaced) object through the registry's own
 * {@code register(ResourceKey, Object, RegistrationInfo)}.
 *
 * <p>The Fabric classes are looked up reflectively because the runtime source set compiles without Fabric API on
 * its classpath (same reason as {@code KernelSounds} and {@code KernelFabricIngredients}); every lookup is cached
 * after the first use.
 */
public final class KernelFabricEnchantments {
	private static final String ENCHANTMENT = "net.minecraft.world.item.enchantment.Enchantment";
	private static final String ENCHANTMENT_UTIL = "net.fabricmc.fabric.impl.item.EnchantmentUtil";

	private static volatile ClassLoader gameLoader;
	private static volatile Class<?> enchantmentType;
	private static volatile Class<?> enchantmentUtilType;
	private static volatile Method determineSource;
	private static volatile Method modify;
	private static volatile Method register;

	private KernelFabricEnchantments() {
	}

	/**
	 * Builds the consumer {@code RegistryDataLoader.loadElementFromResource} passes to
	 * {@code Optional.ifPresentOrElse}.
	 *
	 * @param registry the target registry
	 * @param key      the entry's resource key
	 * @param info     the entry's registration info
	 * @param resource the datapack resource the entry was decoded from (used to classify the pack source)
	 * @return a consumer that applies Fabric's enchantment modify hook and registers the decoded object
	 */
	public static Consumer<Object> lookupConsumer(Object registry, Object key, Object info, Object resource) {
		if (gameLoader == null) {
			ClassLoader loader = registry.getClass().getClassLoader();
			gameLoader = loader != null ? loader : KernelFabricEnchantments.class.getClassLoader();
		}
		return object -> accept(registry, key, info, resource, object);
	}

	private static void accept(Object registry, Object key, Object info, Object resource, Object object) {
		Object value = object;
		if (isEnchantment(object)) {
			Object source = determineSource(resource);
			value = modify(key, object, source);
		}
		register(registry, key, value, info);
	}

	private static boolean isEnchantment(Object object) {
		Class<?> type = enchantmentType;
		if (type == null) {
			try {
				type = Class.forName(ENCHANTMENT, false, gameLoader);
				enchantmentType = type;
			} catch (ReflectiveOperationException | LinkageError unavailable) {
				return false;
			}
		}
		return type.isInstance(object);
	}

	private static Object determineSource(Object resource) {
		Method method = determineSource;
		if (method == null) {
			method = utilMethod("determineSource", 1);
			determineSource = method;
		}
		try {
			return method.invoke(null, resource);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("classify the resource an enchantment was loaded from", unavailable);
		}
	}

	private static Object modify(Object key, Object enchantment, Object source) {
		Method method = modify;
		if (method == null) {
			method = utilMethod("modify", 3);
			modify = method;
		}
		try {
			return method.invoke(null, key, enchantment, source);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("run Fabric's enchantment modify hook", unavailable);
		}
	}

	private static void register(Object registry, Object key, Object value, Object info) {
		Method method = register;
		if (method == null) {
			for (Method candidate : registry.getClass().getMethods()) {
				if ("register".equals(candidate.getName()) && candidate.getParameterCount() == 3) {
					method = candidate;
					break;
				}
			}
			if (method == null) {
				throw failed("find register(ResourceKey, Object, RegistrationInfo) on "
						+ registry.getClass().getName(), new NoSuchMethodException("register"));
			}
			register = method;
		}
		try {
			method.invoke(registry, key, value, info);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("register the decoded entry", unavailable);
		}
	}

	private static Method utilMethod(String name, int parameterCount) {
		Class<?> type = enchantmentUtilType;
		if (type == null) {
			try {
				type = Class.forName(ENCHANTMENT_UTIL, false, gameLoader);
				enchantmentUtilType = type;
			} catch (ReflectiveOperationException | LinkageError unavailable) {
				throw failed("find " + ENCHANTMENT_UTIL, unavailable);
			}
		}
		for (Method candidate : type.getMethods()) {
			if (candidate.getName().equals(name) && candidate.getParameterCount() == parameterCount) {
				return candidate;
			}
		}
		throw failed("find " + ENCHANTMENT_UTIL + "." + name, new NoSuchMethodException(name));
	}

	private static RuntimeException failed(String what, Throwable cause) {
		if (cause instanceof InvocationTargetException target && target.getCause() instanceof RuntimeException runtime) {
			return runtime;
		}
		if (cause instanceof InvocationTargetException target && target.getCause() instanceof Error error) {
			throw error;
		}
		return new IllegalStateException("Fabric enchantment registry bridge could not " + what, cause);
	}
}

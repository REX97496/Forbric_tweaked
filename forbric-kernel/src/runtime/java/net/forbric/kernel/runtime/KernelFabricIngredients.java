/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.runtime;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Set;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.crafting.Ingredient;

/**
 * Wraps the merged {@code Ingredient} network codec so fabric-recipe-api-v1's custom ingredients can cross the
 * wire on the merged 1.21.1 base.
 *
 * <h2>Measured failure</h2>
 *
 * <p>Vanilla 1.21.1 builds {@code Ingredient.CONTENTS_STREAM_CODEC} from {@code getCodec(false).xmap(...)} and
 * fabric-recipe-api-v1's {@code IngredientMixin.useCustomIngredientPacketCodec} wraps that {@code xmap} call with
 * {@code @ModifyExpressionValue} to substitute its {@code CustomIngredientPacketCodec}. On the merged base
 * NeoForge replaced the whole expression with an anonymous {@code new Ingredient$1()} (see {@code javap -p -c} of
 * {@code Ingredient.<clinit>}: {@code new Ingredient$1; invokespecial <init>; putstatic CONTENTS_STREAM_CODEC}),
 * so the {@code PacketCodec.xmap} anchor resolves nowhere, the handler never attaches, and no custom ingredient
 * is recognised on the wire.
 *
 * <h2>What this does</h2>
 *
 * <p>{@code Ingredient.<clinit>} is rewritten by {@code FabricIngredientCodecTransformer} to pass NeoForge's
 * {@code Ingredient$1} through {@link #wrap}. The returned codec writes Fabric's custom-ingredient form under its
 * own negative marker ({@value #MARKER}) so it can never be confused with NeoForge's own {@code -1} marker inside
 * {@code Ingredient$1}; any other first varint is handed to the fallback codec after rewinding the buffer. The
 * encode path mirrors Fabric's {@code CustomIngredientPacketCodec.shouldEncodeFallback}: a custom ingredient is
 * encoded natively only when the current thread's supported-serializer set is null or contains its id, otherwise
 * the vanilla ingredient list is written.
 *
 * <p>The Fabric classes are looked up reflectively because the runtime source set compiles without Fabric API on
 * its classpath (same reason as {@code KernelSounds}); every lookup is cached after the first use.
 */
public final class KernelFabricIngredients {
	/** Never a vanilla item count and distinct from {@code Ingredient$1}'s own {@code -1} NeoForge custom marker. */
	private static final int MARKER = -2;

	private static final String FABRIC_INGREDIENT = "net.fabricmc.fabric.api.recipe.v1.ingredient.FabricIngredient";
	private static final String CUSTOM_INGREDIENT = "net.fabricmc.fabric.api.recipe.v1.ingredient.CustomIngredient";
	private static final String SERIALIZER = "net.fabricmc.fabric.api.recipe.v1.ingredient.CustomIngredientSerializer";
	private static final String SYNC = "net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientSync";

	private static volatile Class<?> fabricIngredientType;
	private static volatile Class<?> customIngredientType;
	private static volatile Class<?> serializerType;
	private static volatile Method getSerializer;
	private static volatile Method getIdentifier;
	private static volatile Method getPacketCodec;
	private static volatile Method serializerGet;
	private static volatile Method toVanilla;
	private static volatile Field supportedIngredients;
	private static volatile Method readLocationMethod;
	private static volatile Method writeLocationMethod;

	private KernelFabricIngredients() {
	}

	/**
	 * Wraps NeoForge's {@code Ingredient$1} codec with Fabric's custom-ingredient wire form.
	 *
	 * @param fallback the codec vanilla/NeoForge would have used for {@code Ingredient.CONTENTS_STREAM_CODEC}
	 * @return a codec that reads and writes Fabric's marker before delegating everything else to {@code fallback}
	 */
	public static StreamCodec<RegistryFriendlyByteBuf, Ingredient> wrap(
			StreamCodec<RegistryFriendlyByteBuf, Ingredient> fallback) {
		return new FabricAwareCodec(fallback);
	}

	private static final class FabricAwareCodec implements StreamCodec<RegistryFriendlyByteBuf, Ingredient> {
		private final StreamCodec<RegistryFriendlyByteBuf, Ingredient> fallback;

		private FabricAwareCodec(StreamCodec<RegistryFriendlyByteBuf, Ingredient> fallback) {
			this.fallback = fallback;
		}

		@Override
		public Ingredient decode(RegistryFriendlyByteBuf buf) {
			int start = buf.readerIndex();
			int marker = buf.readVarInt();
			if (marker != MARKER) {
				buf.readerIndex(start);
				return this.fallback.decode(buf);
			}
			Identifier id = readLocation(buf);
			Object serializer = serializerById(id);
			if (serializer == null) {
				throw new IllegalArgumentException("Unknown custom ingredient serializer id: " + id);
			}
			@SuppressWarnings("unchecked")
			StreamCodec<RegistryFriendlyByteBuf, Object> payload = payloadCodec(serializer);
			Object custom = payload.decode(buf);
			return toVanilla(custom);
		}

		@Override
		public void encode(RegistryFriendlyByteBuf buf, Ingredient ingredient) {
			Object custom = customIngredient(ingredient);
			if (custom != null && !shouldEncodeFallback(custom)) {
				Object serializer = serializerOf(custom);
				buf.writeVarInt(MARKER);
				writeLocation(buf, identifierOf(serializer));
				@SuppressWarnings("unchecked")
				StreamCodec<RegistryFriendlyByteBuf, Object> payload = payloadCodec(serializer);
				payload.encode(buf, custom);
				return;
			}
			this.fallback.encode(buf, ingredient);
		}
	}

	/** Mirrors {@code CustomIngredientPacketCodec.shouldEncodeFallback}. */
	private static boolean shouldEncodeFallback(Object custom) {
		Set<?> supported = supportedIngredients();
		return supported != null && !supported.contains(identifierOf(serializerOf(custom)));
	}

	private static Object customIngredient(Ingredient ingredient) {
		Class<?> type = fabricIngredient();
		if (type == null || !type.isInstance(ingredient)) return null;
		try {
			return type.getMethod("getCustomIngredient").invoke(ingredient);
		} catch (ReflectiveOperationException | RuntimeException unavailable) {
			return null;
		}
	}

	private static Object serializerOf(Object custom) {
		Method method = getSerializer;
		if (method == null) {
			method = method(customIngredientType(), "getSerializer");
			getSerializer = method;
		}
		try {
			return method.invoke(custom);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("read the serializer of a custom ingredient", unavailable);
		}
	}

	private static Identifier identifierOf(Object serializer) {
		Method method = getIdentifier;
		if (method == null) {
			method = method(serializerType(), "getIdentifier");
			getIdentifier = method;
		}
		try {
			return (Identifier) method.invoke(serializer);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("read a custom ingredient serializer's identifier", unavailable);
		}
	}

	private static Object serializerById(Identifier id) {
		Method method = serializerGet;
		if (method == null) {
			method = method(serializerType(), "get", Identifier.class);
			serializerGet = method;
		}
		try {
			return method.invoke(null, id);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("look up custom ingredient serializer " + id, unavailable);
		}
	}

	@SuppressWarnings("unchecked")
	private static StreamCodec<RegistryFriendlyByteBuf, Object> payloadCodec(Object serializer) {
		Method method = getPacketCodec;
		if (method == null) {
			method = method(serializerType(), "getPacketCodec");
			getPacketCodec = method;
		}
		try {
			return (StreamCodec<RegistryFriendlyByteBuf, Object>) method.invoke(serializer);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("read a custom ingredient serializer's packet codec", unavailable);
		}
	}

	private static Ingredient toVanilla(Object custom) {
		Method method = toVanilla;
		if (method == null) {
			method = method(customIngredientType(), "toVanilla");
			toVanilla = method;
		}
		try {
			return (Ingredient) method.invoke(custom);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("convert a decoded custom ingredient to vanilla", unavailable);
		}
	}

	private static Set<?> supportedIngredients() {
		try {
			Field field = supportedIngredients;
			if (field == null) {
				field = Class.forName(SYNC, false, loader()).getField("CURRENT_SUPPORTED_INGREDIENTS");
				supportedIngredients = field;
			}
			Object threadLocal = field.get(null);
			return threadLocal instanceof ThreadLocal<?> local ? (Set<?>) local.get() : null;
		} catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
			return null;
		}
	}

	private static Class<?> fabricIngredient() {
		Class<?> type = fabricIngredientType;
		if (type == null) {
			try {
				type = Class.forName(FABRIC_INGREDIENT, false, loader());
				fabricIngredientType = type;
			} catch (ReflectiveOperationException | LinkageError unavailable) {
				return null;
			}
		}
		return type;
	}

	private static Class<?> customIngredientType() {
		Class<?> type = customIngredientType;
		if (type == null) {
			try {
				type = Class.forName(CUSTOM_INGREDIENT, false, loader());
				customIngredientType = type;
			} catch (ReflectiveOperationException | LinkageError unavailable) {
				throw failed("find " + CUSTOM_INGREDIENT, unavailable);
			}
		}
		return type;
	}

	private static Class<?> serializerType() {
		Class<?> type = serializerType;
		if (type == null) {
			try {
				type = Class.forName(SERIALIZER, false, loader());
				serializerType = type;
			} catch (ReflectiveOperationException | LinkageError unavailable) {
				throw failed("find " + SERIALIZER, unavailable);
			}
		}
		return type;
	}

	private static Identifier readLocation(RegistryFriendlyByteBuf buf) {
		Method method = readLocationMethod;
		if (method == null) {
			method = locationCodecMethod("readIdentifier", "readResourceLocation");
			readLocationMethod = method;
		}
		try {
			return (Identifier) method.invoke(buf);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("read a resource location from the buffer", unavailable);
		}
	}

	private static void writeLocation(RegistryFriendlyByteBuf buf, Identifier id) {
		Method method = writeLocationMethod;
		if (method == null) {
			method = locationCodecMethod("writeIdentifier", "writeResourceLocation");
			writeLocationMethod = method;
		}
		try {
			method.invoke(buf, id);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("write a resource location to the buffer", unavailable);
		}
	}

	/** 26.x spells these {@code readIdentifier}/{@code writeIdentifier}; 1.21.1 spells them {@code ...ResourceLocation}. */
	private static Method locationCodecMethod(String mojmapName, String legacyName) {
		for (String name : new String[] {mojmapName, legacyName}) {
			for (Method candidate : RegistryFriendlyByteBuf.class.getMethods()) {
				if (candidate.getName().equals(name)) {
					return candidate;
				}
			}
		}
		throw failed("find " + mojmapName + " / " + legacyName + " on RegistryFriendlyByteBuf",
				new NoSuchMethodException(mojmapName));
	}

	private static Method method(Class<?> type, String name, Class<?>... parameters) {
		try {
			return type.getMethod(name, parameters);
		} catch (ReflectiveOperationException unavailable) {
			throw failed("find " + type.getName() + "." + name, unavailable);
		}
	}

	private static ClassLoader loader() {
		ClassLoader loader = Ingredient.class.getClassLoader();
		return loader != null ? loader : KernelFabricIngredients.class.getClassLoader();
	}

	private static RuntimeException failed(String what, Throwable cause) {
		if (cause instanceof InvocationTargetException target && target.getCause() instanceof RuntimeException runtime) {
			return runtime;
		}
		if (cause instanceof InvocationTargetException target && target.getCause() instanceof Error error) {
			throw error;
		}
		return new IllegalStateException("Fabric custom ingredient bridge could not " + what, cause);
	}
}

/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.classloading;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import net.forbric.kernel.util.ForbricLog;
import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.transform.TransformContext;

/**
 * The kernel's single sovereign transforming class loader — the one and only loader that defines the game +
 * ecosystem classes, applying the unified transform pipeline as each class is defined.
 *
 * <p>This replaces Fabric's Knot (and Forge's ModLauncher/securemodules) with one flat, JPMS-free loader. It is
 * child-first for the jars it owns (the merged base + the Forge/NeoForge runtime carriers + the kernel's game-side
 * runtime jar + mod jars) and parent-first for everything shared with the boot side (ASM, Mixin, logging, the
 * kernel boot classes) — see {@link DelegationPolicy}.
 *
 * <p>The transform hook is injected by the boot orchestrator: {@code (binaryName, classBytes) -> newBytes}. It
 * runs the {@code TransformChain} (Access, merged-base compat, the kernel redirectors) and, last, Mixin. A
 * {@code null}/identity return means "unchanged".
 */
public final class ForbricClassLoader extends URLClassLoader {
	static {
		ClassLoader.registerAsParallelCapable();
	}

	private final ClassLoader parent;
	private volatile ClassLoader fallbackClassLoader;
	private final DefinedClassEvidence definitionEvidence = new DefinedClassEvidence();
	private final RequiredAncestorCompositions ancestorCompositions = new RequiredAncestorCompositions();
	private final PlatformAncestorBridges ancestorBridges = new PlatformAncestorBridges();

	/** Registers a source-protocol proof checked against the final bytes before defining a required class. */
	public void registerAncestorComposition(net.forbric.api.AncestorComposition proof) {
		ancestorCompositions.register(proof);
	}

	/** One {@link ProtectionDomain} per owned jar, keyed by the jar URL's spelling. See {@link #domainFor}. */
	private final Map<String, ProtectionDomain> domains = new ConcurrentHashMap<>();
	public record ModOrigin(Ecosystem ecosystem, String modId) { }
	private volatile Map<String, ModOrigin> modOrigins = Map.of();

	/**
	 * Fabric's Knot keeps its weaver at {@code KnotClassLoader.delegate.mixinTransformer}, and a Fabric mod that
	 * decorates the weaver reaches it by reflection on whatever loader defined its classes: this field by name, then
	 * that field on the object it holds. Same name here, holding an object with Knot's field, which the class pipeline
	 * reads back. See {@link net.forbric.kernel.mixin.MixinPlatformIdentity}.
	 */
	private final net.forbric.kernel.mixin.MixinPlatformIdentity.KnotDelegate delegate =
			new net.forbric.kernel.mixin.MixinPlatformIdentity.KnotDelegate();

	/** What {@code delegate} holds, for the Mixin bootstrap to attach once the weaver exists. */
	public net.forbric.kernel.mixin.MixinPlatformIdentity.KnotDelegate knotDelegate() {
		return delegate;
	}

	private volatile BiFunction<String, byte[], byte[]> transformer = (n, b) -> b;
	private volatile BiFunction<String, byte[], byte[]> mixinTransformer = (n, b) -> b;
	private final java.util.concurrent.atomic.AtomicLong bytecodeConfiguration = new java.util.concurrent.atomic.AtomicLong();
	private record ClassEpoch(long version,Thread registration){}
	private final ConcurrentHashMap<String,java.util.concurrent.atomic.AtomicReference<ClassEpoch>> bytecodeEpochs=new ConcurrentHashMap<>();
	private final Set<String> activeDefinitions=ConcurrentHashMap.newKeySet();
	/**
	 * {@code -Dforbric.deferLinkTimeTypes=off}: a class defined while a Mixin weave is open is defined exactly as
	 * written, and verifying it may define game classes before any mixin can reach them. See {@link VerifierTypeDeferral}.
	 */
	public static final String DEFER_LINK_TIME_TYPES = "forbric.deferLinkTimeTypes";
	/** A Mixin weave open on this thread, and what the classes defined inside it had deferred. */
	private static final class OpenWeave {
		final String name;
		final List<String> classes = new java.util.ArrayList<>();
		final Set<String> types = new java.util.TreeSet<>();
		int casts;

		OpenWeave(String name) {
			this.name = name;
		}
	}
	/** The Mixin weaves open on this thread, innermost last. Per loader: another loader's weave is not ours. */
	private final ThreadLocal<java.util.ArrayDeque<OpenWeave>> weaving = ThreadLocal.withInitial(java.util.ArrayDeque::new);
	public record BytecodeGeneration(long configuration,Object target){}
	private record PreMixinEntry(BytecodeGeneration generation,java.lang.ref.SoftReference<byte[]> bytes){}

	public ForbricClassLoader(URL[] ownedJars, ClassLoader parent) {
		super("forbric", ownedJars, parent);
		this.parent = parent;
	}

	@Override
	public void close() throws IOException {
		try { super.close(); }
		finally { net.forbric.api.ProtocolExtensions.release(this); net.forbric.api.VirtualProperties.release(this); net.forbric.kernel.mixin.MixinAbsorbedCallbackTransport.release(this); net.forbric.kernel.mixin.MixinOperationSeamTransport.release(this); }
	}

	/** Records the selected metadata, not package prefixes, as the source of transform provenance. */
	public void setModOrigins(java.util.Collection<DiscoveredMod> mods) {
		Map<String, ModOrigin> origins = new java.util.LinkedHashMap<>();
		Set<String> ambiguous = new java.util.HashSet<>();
		for (DiscoveredMod mod : mods) {
			if (mod == null || mod.getSource() == null || mod.getSource().isBlank()) continue;
			try {
				String source = java.nio.file.Path.of(mod.getSource()).toAbsolutePath().normalize().toUri().toURL().toString();
				if (ambiguous.contains(source)) continue;
				ModOrigin origin = new ModOrigin(mod.getEcosystem(), mod.getId());
				ModOrigin previous = origins.get(source);
				if (previous != null && previous.ecosystem() != origin.ecosystem()) {
					origins.remove(source); ambiguous.add(source);
				} else if (previous != null && !java.util.Objects.equals(previous.modId(), origin.modId())) {
					origins.put(source, new ModOrigin(origin.ecosystem(), null));
				} else origins.put(source, origin);
			} catch (java.net.MalformedURLException | java.nio.file.InvalidPathException ignored) {
				// An unknown source remains unattributed; it must never be guessed from a class name.
			}
		}
		modOrigins = Map.copyOf(origins);
		bytecodeConfiguration.incrementAndGet();
		preMixin.clear();
	}

	/** The actual winner of classpath lookup, equally available before definition and during Mixin inspection. */
	public ModOrigin originOfResource(String binaryName) {
		String path = binaryName.replace('.', '/') + ".class";
		URL resource = findResource(path);
		if (resource == null) resource = rescueResource(path);
		if (resource == null) return null;
		String source = jarUrlOf(resource);
		ModOrigin jar = modOrigins.get(source);
		if (jar != null || "jar".equals(resource.getProtocol())) return jar;
		// Directory-backed development mods are attributed to their root, not to an individual class URL.
		String url = resource.toString();
		return url.endsWith(path) ? modOrigins.get(url.substring(0, url.length() - path.length())) : null;
	}

	public Ecosystem ecosystemOfResource(String binaryName) {
		ModOrigin origin = originOfResource(binaryName);
		return origin == null ? null : origin.ecosystem();
	}

	/**
	 * The ecosystem whose code a class this loader defined is: the arbitrated family of the jar it was defined from
	 * ({@link #familyOfClass}), else the selected mod that owns its class file ({@link #ecosystemOfResource}). Null for
	 * a class another loader defined, and for one no single ecosystem owns — the merged base, a runtime carrier, a
	 * library, a jar two ecosystems claim.
	 */
	public Ecosystem ecosystemOfClass(Class<?> type) {
		if (type == null || type.getClassLoader() != this) return null;
		LoaderProbePolicy.Family family = familyOfClass(type.getName());
		if (family != null) {
			return switch (family) {
				case FABRIC -> Ecosystem.FABRIC;
				case FORGE -> Ecosystem.FORGE;
				case NEOFORGE -> Ecosystem.NEOFORGE;
			};
		}
		return ecosystemOfResource(type.getName());
	}

	public TransformContext contextFor(String binaryName, TransformContext base) {
		ModOrigin origin = originOfResource(binaryName);
		return base.withSource(origin == null ? null : origin.ecosystem(), origin == null ? null : origin.modId());
	}

	/**
	 * Adds a jar to the set this loader owns, at runtime, after boot.
	 *
	 * <p>{@code URLClassLoader} declares this {@code protected}, and mods that unpack their real payload during
	 * {@code preLaunch} look for it with {@code getDeclaredMethod}, which does not search superclasses — so a
	 * protected inherited method reads to them as absent. Essential's stage-2 loader probes for exactly this
	 * signature and, not finding it, gives up with "Failed to add Essential jar to parent ClassLoader".
	 *
	 * <p>Overriding it public is also the honest contract: a jar added here is OWNED, so its classes go through the
	 * whole pipeline (access tweakers, the compat chain, then Mixin) like any other mod's — which is what a mod
	 * extending the classpath at runtime expects, and what Fabric's own {@code addToClassPath} gives it.
	 */
	@Override
	public void addURL(URL url) {
		super.addURL(url);
	}

	/**
	 * Attaches a mod's extracted runtime archives to the transforming loader. Universal mods such as
	 * SimpleGUI expose their payload through a URLClassLoader and reflectively request this interface.
	 * Owning those URLs keeps game types, access transforms and Mixin on the same loader, rather than
	 * defining a second copy through a child that delegates back here. Like addURL, this does not unload
	 * previously attached archives; a null value only clears the fallback marker used by runtime bridges.
	 */
	public synchronized void setFallbackClassLoader(ClassLoader fallback) {
		if (fallback == null) { fallbackClassLoader = null; return; }
		if (fallback == this || !(fallback instanceof URLClassLoader urls)) {
			throw new IllegalArgumentException("A runtime fallback must expose its archives through URLClassLoader");
		}
		for (URL url : urls.getURLs()) addURL(url);
		fallbackClassLoader = fallback;
		bytecodeConfiguration.incrementAndGet();
		preMixin.clear();
	}

	/** Installs the pre-mixin transform chain (Access, compat, the kernel redirectors). Call once, before any load. */
	public void setTransformer(BiFunction<String, byte[], byte[]> transformer) {
		this.transformer = transformer == null ? (n, b) -> b : transformer;
		bytecodeConfiguration.incrementAndGet();
		// Anything remembered before the chain existed was remembered UNTRANSFORMED. Mixin would then inspect
		// bytes that do not match the ones this loader defines, which is the one way this cache could be wrong.
		preMixin.clear();
		chainInstalled = true;
	}

	/**
	 * Transformed bytes Mixin has already been shown, kept so it need not be rebuilt.
	 *
	 * <p>{@link #getPreMixinClassBytes} re-read the jar and re-ran the WHOLE transform chain on every call, and
	 * Mixin asks repeatedly for the same classes — each anchor it resolves walks its target's superclass chain,
	 * and the chains of the game's own types are asked about again and again.
	 *
	 * <p>Soft references rather than a plain map: these are whole class files and the set Mixin asks about is not
	 * bounded by anything the kernel controls, so the JVM is left free to drop them under memory pressure. A drop
	 * costs one rebuild, which is what every call used to cost.
	 */
	private final java.util.Map<String, PreMixinEntry> preMixin = new ConcurrentHashMap<>();

	/** False until the transform chain is installed; see {@link #setTransformer}. */
	private volatile boolean chainInstalled;

	private byte[] rememberedPreMixin(String name,BytecodeGeneration generation) {
		PreMixinEntry held = preMixin.get(name);
		return held == null || !held.generation.equals(generation) ? null : held.bytes.get();
	}

	private void rememberPreMixin(String name, byte[] bytes,BytecodeGeneration generation) {
		// Never before the chain is installed: the answer would be the untransformed class, and it would then be
		// handed out for the rest of the run.
		if (chainInstalled) {
			PreMixinEntry entry=new PreMixinEntry(generation,new java.lang.ref.SoftReference<>(bytes));preMixin.put(name,entry);
			if(!isBytecodeGenerationCurrent(name,generation))preMixin.remove(name,entry);
		}
	}
	private java.util.concurrent.atomic.AtomicReference<ClassEpoch> epoch(String name){return bytecodeEpochs.computeIfAbsent(name,ignored->new java.util.concurrent.atomic.AtomicReference<>(new ClassEpoch(0,null)));}
	/** A lock-free inspection generation. Transform work must never hold a target's class-loading lock. */
	public BytecodeGeneration bytecodeGeneration(String requested){String name=requested.replace('/','.');for(;;){ClassEpoch state=epoch(name).get();if(state.registration!=null){if(state.registration==Thread.currentThread())throw new IllegalStateException("Class-byte inspection during registration of "+name);java.util.concurrent.locks.LockSupport.parkNanos(100_000);continue;}long configuration=bytecodeConfiguration.get();if(epoch(name).get()==state)return new BytecodeGeneration(configuration,state);}}
	public boolean isBytecodeGenerationCurrent(String requested,BytecodeGeneration generation){if(generation==null)return false;ClassEpoch state=epoch(requested.replace('/','.')).get();return state.registration==null&&generation.configuration==bytecodeConfiguration.get()&&generation.target==state;}
	private void invalidateBytecode(String name){epoch(name).updateAndGet(state->new ClassEpoch(state.version+1,state.registration));preMixin.remove(name);}
	/** Register metadata only while this loader has not defined/initiated the target. The callback must publish
	 * its own plan atomically; arbitrary Runnable side effects cannot be rolled back by a bytecode cache. Even
	 * when it throws, every reader built during the attempt is invalidated before inspection can resume. */
	public boolean registerBeforeDefinition(String requested,Runnable registration){String name=requested.replace('/','.');java.util.Objects.requireNonNull(registration);synchronized(getClassLoadingLock(name)){
		if(findLoadedClass(name)!=null||activeDefinitions.contains(name))return false;var epoch=epoch(name);ClassEpoch before=epoch.get();if(before.registration!=null)throw new IllegalStateException("Nested registration of "+name);
		epoch.set(new ClassEpoch(before.version+1,Thread.currentThread()));preMixin.remove(name);
		try{registration.run();return true;}finally{epoch.updateAndGet(state->new ClassEpoch(state.version+1,null));preMixin.remove(name);}
	}}

	/**
	 * Jars that were SUPERSEDED by another copy of the same mod, consulted ONLY when a class is in no owned jar.
	 *
	 * <p>Cross-jar arbitration keeps one jar per mod id and drops the other, which is required: two builds of one
	 * mod share most class NAMES but not their bytes (measured: 90 of Jade's 436 shared classes differ, 29 of
	 * lithostitched's 346), so putting both on the classpath would mix two builds under first-URL-wins. What that
	 * costs is the loser's handful of platform-only classes — 40 across the nine superseded jars of the merged pack,
	 * 0 to 17 each.
	 *
	 * <p>Nothing in that pack referenced any of them, but a mod that IS built against the other side's platform
	 * class would hit a bare {@code NoClassDefFoundError} with nothing pointing at the cause. Serving them as a
	 * last resort closes that: because this is reached only after {@link #findResource} misses, it cannot shadow the
	 * winner — the disjointness is structural rather than something to compute and trust.
	 *
	 * <p><b>Classes only, never resources.</b> The superseded jar's {@code *.mixins.json} and {@code assets/} must
	 * stay unreachable — not applying them twice is the whole point of suppressing it.
	 *
	 * <p><b>This fixes linkage, not initialisation.</b> A platform class whose own side never ran its {@code @Mod} /
	 * entrypoint may still fail on state that was never set up. That case needs the mod pinned to the other
	 * ecosystem instead, which is what the rescue log line tells the user to do.
	 */
	public void setRescueJars(List<URL> jars) {
		rescue = (jars == null || jars.isEmpty()) ? null : new URLClassLoader(jars.toArray(new URL[0]), null);
	}

	private volatile URLClassLoader rescue;
	private static final Set<String> RESCUED = ConcurrentHashMap.newKeySet();

	/** Classes defined unchanged because the kernel suppressed the mixin that would have carried them. */
	private static final Set<String> SUPPRESSED_DEFINED = ConcurrentHashMap.newKeySet();

	/** A class the owned jars do not have, from a superseded jar. Null when there is no rescue set or no such class. */
	private URL rescueResource(String path) {
		URLClassLoader superseded = rescue;
		return superseded == null ? null : superseded.findResource(path);
	}

	/**
	 * Offers a class synthesized by a transformer (class-tweaker enum extension) for definition on demand. The
	 * bytes are used verbatim; the class is defined the first time something loads it.
	 *
	 * @param internalName the ASM internal name ({@code a/b/C})
	 */
	public void putGeneratedClass(String internalName, byte[] bytes) {
		String binary = internalName.replace('/', '.');
		generatedClasses.put(binary, bytes);
		// Whatever Mixin was shown for this name before is no longer what the loader will define.
		invalidateBytecode(binary);
	}

	/**
	 * Installs the Mixin weaver, which runs strictly AFTER {@link #setTransformer the chain} — the last stage of
	 * the pipeline, as Mixin requires.
	 *
	 * <p>It is invoked with {@code null} bytes for a class not present in any owned jar: that is Mixin's
	 * class-GENERATION path (e.g. {@code org.spongepowered.asm.synthetic.*} argument classes), which must return
	 * bytes or {@code null}. It must not be given already-woven bytes, or it would weave its own output.
	 */
	public void setMixinTransformer(BiFunction<String, byte[], byte[]> mixinTransformer) {
		this.mixinTransformer = mixinTransformer == null ? (n, b) -> b : mixinTransformer;
	}

	/**
	 * The bytes Mixin's bytecode provider must see for {@code name}: read from the owned jars and put through the
	 * pre-mixin chain, but NOT woven. Falls back to the parent's resources for library classes Mixin inspects
	 * (superclasses, interfaces), which are never transformed. {@code null} if the class has no bytes anywhere.
	 */
	public byte[] getPreMixinClassBytes(String requested) {
		// Mixin asks by binary (dotted) name; a mod using the bytecode provider directly may ask by INTERNAL name
		// (fabric-item-api's tooltip-order scrape passes Type.getInternalName(ItemStack.class)). The chain's
		// transformers compare binary names, so a slashed name would silently skip every repair and the caller
		// would be handed bytes the game never runs — and the cache would hold two entries for one class.
		String name = requested.replace('/', '.');
		for(;;){BytecodeGeneration generation=bytecodeGeneration(name);byte[] remembered=rememberedPreMixin(name,generation);
			if(remembered!=null&&isBytecodeGenerationCurrent(name,generation))return remembered;
			byte[] result=buildPreMixinClassBytes(name);if(!isBytecodeGenerationCurrent(name,generation))continue;
			if(result!=null)rememberPreMixin(name,result,generation);if(isBytecodeGenerationCurrent(name,generation))return result;
		}
	}
	private byte[] buildPreMixinClassBytes(String name){

		String path = name.replace('.', '/') + ".class";
		URL resource = findResource(path);
		if (resource == null) {
			// The same order tryDefineGameClass defines in: offered bytes, verbatim, before a superseded jar. Without
			// this Mixin found NO class for an offered name (a class-tweaker enum extension, the Mod Menu API
			// stand-in) while the loader defined one, so a mixin whose target's hierarchy runs through it could not
			// be resolved here although it resolves on the instance where a jar carries the same class.
			byte[] generated = generatedClasses.get(name);
			if (generated != null) return generated;
		}
		// Same last-resort as tryDefineGameClass, or Mixin would inspect different bytes than the ones defined.
		if (resource == null) resource = rescueResource(path);

		if (resource != null) {
			byte[] raw = read(resource);
			if (raw == null) return null;

			byte[] transformed = transformer.apply(name, raw);
			byte[] result = transformed == null ? raw : transformed;
			return net.forbric.kernel.mixin.MixinOperationSeamTransport.transform(this, name, net.forbric.kernel.mixin.MixinAbsorbedCallbackTransport.transform(this, name, result));
		}

		try (InputStream in = parent.getResourceAsStream(path)) {
			return in == null ? null : in.readAllBytes();
		} catch (IOException e) {
			return null;
		}
	}

	/** Whether this loader has already defined {@code name} (Mixin's {@code IClassTracker}). */
	public boolean isClassLoadedByName(String name) {
		synchronized (getClassLoadingLock(name)) {
			return findLoadedClass(name) != null;
		}
	}

	/** Resource lookup for Mixin config JSONs: this loader's own jars first, then the parent. */
	public InputStream getGameResourceAsStream(String name) {
		URL url = findResource(name);

		if (url != null) {
			try {
				return url.openStream();
			} catch (IOException e) {
				return null;
			}
		}

		return parent.getResourceAsStream(name);
	}

	private static byte[] read(URL resource) {
		try (InputStream in = resource.openStream()) {
			return in.readAllBytes();
		} catch (IOException e) {
			return null;
		}
	}

	/**
	 * Defines a kernel-generated class in THIS loader, so generated glue (e.g. the container-factory's
	 * {@code ModContainer} subclass) shares the game's class identity and can extend game/ecosystem types.
	 * The bytes are used verbatim (no transform). Returns the already-defined class if present.
	 */
	public Class<?> defineRuntimeClass(String binaryName, byte[] bytes) {
		synchronized (getClassLoadingLock(binaryName)) {
			Class<?> existing = findLoadedClass(binaryName);
			if (existing != null) return existing;
			if(epoch(binaryName).get().registration!=null)throw new IllegalStateException("Class definition during registration of "+binaryName);
			definePackageIfNeeded(binaryName, null); // generated class, no owning jar
			return define(binaryName, bytes, null);
		}
	}

	@Override
	protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
		synchronized (getClassLoadingLock(name)) {
			Class<?> c = findLoadedClass(name);
			if (c == null) {
				// -Dforbric.fabricImpl=off: the shipped Fabric Loader internals are not there, as before they were.
				if (FabricLoaderInternals.withheld(name)) {
					throw new ClassNotFoundException(name + " (withheld: -D" + FabricLoaderInternals.SWITCH + "=off)");
				}
				if (DelegationPolicy.alwaysParent(name)) {
					noteProbedLoad(name, "delegated to the parent (DelegationPolicy.alwaysParent)");
					c = parent.loadClass(name);
				} else if (DelegationPolicy.alwaysGame(name)) {
					noteProbedLoad(name, "defined here (DelegationPolicy.alwaysGame)");
					c = defineGameClass(name); // must be here; if bytes missing this throws (a real error)
				} else {
					// Child-first for owned jars, else parent. Catches game/mod classes without a package list,
					// while MC libraries (DataFixerUpper, Brigadier, netty, guava, joptsimple) fall to the parent.
					c = tryDefineGameClass(name);
					if (c == null) {
						noteProbedLoad(name, "not in any owned jar — delegated to the parent");
						c = parent.loadClass(name);
					} else {
						noteProbedLoad(name, "defined here (child-first, owned jar)");
					}
				}
			} else {
				noteProbedLoad(name, "already loaded in this loader");
			}
			if (resolve) resolveClass(c);
			return c;
		}
	}

	/** Names asked for with {@code -Dforbric.probeClassLoads=a.B,c.D}; empty in a normal run. */
	private static final java.util.Set<String> PROBED_LOADS = java.util.Set.of(
			System.getProperty("forbric.probeClassLoads", "").split(",")).stream()
			.map(String::trim).filter(s -> !s.isEmpty()).collect(java.util.stream.Collectors.toUnmodifiableSet());

	private static final java.util.Set<String> PROBED_SAID = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * Says which branch of {@link #loadClass} answered a probed name, and who asked.
	 *
	 * <p>{@code TransformChain} can only report classes it was handed; a class that never reached the chain is
	 * either never asked for or served by another loader, and the two look identical in every other line of the log.
	 * Measured on 1.21.1 with {@code -Dforbric.refmapKeys=true}: {@code ClientLevel$EntityCallbacks} never reached
	 * the chain in two boots, while the client joined a world in both — so the question is not "did it load" but
	 * "who answered", and this line answers that one.
	 */
	private static void noteProbedLoad(String name, String how) {
		if (PROBED_LOADS.isEmpty() || !PROBED_LOADS.contains(name)) return;
		if (!PROBED_SAID.add(name + "|" + how)) return;
		StringBuilder who = new StringBuilder();
		StackTraceElement[] trace = new Throwable().getStackTrace();
		for (int i = 0; i < trace.length && who.length() < 220; i++) {
			StackTraceElement frame = trace[i];
			if (frame.getClassName().equals(ForbricClassLoader.class.getName())) continue;
			who.append(who.length() == 0 ? "" : " <- ").append(frame.getClassName()).append('.').append(frame.getMethodName());
		}
		ForbricLog.durableInfo("[Forbric/LoadProbe] %s: %s; asked by %s", name, how, who);
	}

	private Class<?> defineGameClass(String name) throws ClassNotFoundException {
		Class<?> c = tryDefineGameClass(name);
		if (c == null) {
			throw new ClassNotFoundException(name + " (game-side, but not found in any kernel-owned jar)");
		}
		return c;
	}

	/**
	 * Reads {@code name} from this loader's own jars, runs the pipeline (chain, then Mixin), defines it.
	 *
	 * <p>When the class is in no owned jar the pre-mixin bytes are {@code null} and Mixin is still consulted: that
	 * is how a mixin-GENERATED class ({@code org.spongepowered.asm.synthetic.*}) comes into being. If Mixin does
	 * not generate it either, this returns {@code null} and the caller falls back to the parent.
	 */
	private Class<?> tryDefineGameClass(String name) {
		if(epoch(name).get().registration!=null)throw new IllegalStateException("Class definition during registration of "+name);
		boolean outer=activeDefinitions.add(name);try{return buildAndDefineGameClass(name);}finally{if(outer)activeDefinitions.remove(name);}
	}
	private Class<?> buildAndDefineGameClass(String name) {
		if (name.startsWith("net.minecraftforge.") && name.contains("__")) {
			Class<?> wrapper = defineEventBusWrapper(name);
			if (wrapper != null) return wrapper;
		}
		String path = name.replace('.', '/') + ".class";
		URL resource = findResource(path); // this loader's own URLs only
		byte[] bytes = null;

		if (resource != null) {
			bytes = read(resource);
			if (bytes == null) return null;

			// Before the chain runs: LoaderProbeRewriter needs to know which loader family owns this class in
			// order to bake the right answer into its Class.forName call sites.
			if (!jarFamilies.isEmpty()) rememberOrigin(name, resource);

			byte[] transformed = transformer.apply(name, bytes);
			if (transformed != null) bytes = transformed;
		} else {
			// A transformer-synthesized class (class-tweaker enum extension) has no jar to come from.
			byte[] generated = generatedClasses.get(name);

			if (generated != null) {
				definePackageIfNeeded(name, null);
				// No jar to point at: a synthesized class genuinely has no code source.
				return define(name, generated, null);
			}

			// Last resort: a jar that cross-jar arbitration superseded. Reached only because no owned jar has this
			// class, so it cannot shadow the winner — see setRescueJars.
			resource = rescueResource(path);
			if (resource != null) {
				bytes = read(resource);
				if (bytes == null) return null;
				if (RESCUED.add(name)) {
					ForbricLog.info("[Forbric/DupeId] served %s from a superseded jar — no loaded mod provides it. "
							+ "If this mod then fails on uninitialised state, pin it to that ecosystem instead "
							+ "(forbric-mods.txt, or -Dforbric.modOwner=<id>=<loader>)", name);
				}
				byte[] transformed = transformer.apply(name, bytes);
				if (transformed != null) bytes = transformed;
			}
		}

		bytes = net.forbric.kernel.mixin.MixinAbsorbedCallbackTransport.transform(this, name, bytes);
		bytes = net.forbric.kernel.mixin.MixinOperationSeamTransport.transform(this, name, bytes);
		java.util.ArrayDeque<OpenWeave> open = weaving.get();
		OpenWeave weave = new OpenWeave(name);
		open.addLast(weave);
		byte[] woven;
		try {
			woven = mixinTransformer.apply(name, bytes);
		} catch (org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError refused) {
			// Mixin refuses a class whose mixin this service removed from the config ("The mixin is missing"). A mod
			// that only REFERENCES that class then loses its initialiser — measured: fabric-data-attachment-api-v1's
			// AttachmentChange.<clinit> asked for CustomPayloadS2CPacketAccessor and the whole client entrypoint died
			// with NoClassDefFoundError. Defining it unchanged keeps the reference loadable; only actually calling an
			// unbound accessor throws, which is the honest failure for a class the merge cannot bind.
			if (bytes == null || !net.forbric.kernel.mixin.ForbricMixinService.wasDropped(name)) throw refused;
			net.forbric.kernel.mixin.SuppressedAccessorBodies.Result bodies =
					net.forbric.kernel.mixin.SuppressedAccessorBodies.implement(bytes);
			if (SUPPRESSED_DEFINED.add(name)) {
				ForbricLog.warn("[Forbric/Mixin] %s is a mixin this kernel suppressed on the merged base; defined it "
						+ "anyway so a mod that references it still loads — %s"
						+ (bodies.implemented() > 0
								? "; its @Accessor/@Invoker bodies now read and write their fields reflectively"
								: "; what it adds is not here, so calling it throws instead of the class being missing"),
						name, bodies.implemented() > 0 ? bodies.implemented() + " stub(s) implemented" : "no stub to implement");
			}
			bytes = bodies.bytes();
			woven = null;
		} finally {
			open.removeLast();
		}
		if (!weave.classes.isEmpty()) reportDeferrals(weave);
		if (woven != null) bytes = woven;
		if (bytes == null) return null;
		// Defined from inside another class's weave -- where Mixin builds and consults every config plugin, and where
		// it refuses to weave anything else. Verifying this class must not define classes Mixin cannot weave yet.
		if (!open.isEmpty()) bytes = deferLinkTimeTypes(bytes, open.peekLast(), name);

		dumpIfAsked(name, bytes);
		definePackageIfNeeded(name, resource);
		Class<?> defined = define(name, bytes, domainFor(resource));
		// A platform carrier's class whose superclass another platform's carrier serves: the merged base's proved
		// ancestor bridge, reported once as it takes effect. See PlatformAncestorBridges.
		if (resource != null && !runtimeJarFamilies.isEmpty())
			ancestorBridges.observe(bytes, familyOfUrl(resource, runtimeJarFamilies), this::carrierOfClass);
		return defined;
	}

	/**
	 * The listener wrapper the Forge eventbus asks its launcher for, generated here instead of by ModLauncher.
	 *
	 * <p>{@code EventBus.registerObject} does not call a {@code @SubscribeEvent} method directly. It asks its
	 * {@code ClassLoaderFactory} for a wrapper class named
	 * {@code <owner package>.__<owner simple name>_<method>_<event simple name>}, and on a real Forge that class is
	 * produced by ModLauncher during transformation: {@code ModLauncherFactory.createWrapper} queues the method in
	 * a pending cache and then calls {@code Class.forName}, expecting the transformer service to have filled the
	 * class in on the way. There is no ModLauncher here, so the lookup reached
	 *
	 * <pre>ClassNotFoundException: net.minecraftforge.common.__ForgeInternalHandler_onConnectionStart_ConnectionStartEvent</pre>
	 *
	 * <p>for every {@code @SubscribeEvent} on every object - 12 of them for Forge's own {@code ForgeInternalHandler}
	 * alone - and each one was logged as {@code Error registering event handler} while the listener silently did
	 * not exist. The eventbus exposes the other half of that contract: {@code hasPendingWrapperClass(name)} says the
	 * name is one it is waiting for, and {@code processWrapperClass(name, ClassNode)} fills the node in. So this
	 * asks for the node, writes it out and defines it.
	 *
	 * <p>Reflective because the eventbus is not on this module's compile classpath and its ASM is whichever copy the
	 * game loader resolved. Any failure returns {@code null} and leaves the previous behaviour - the class is simply
	 * absent - so this cannot make a working launch worse.
	 */
	/**
	 * Writes one class's final bytes out for inspection, when {@code -Dforbric.dumpClass=<suffix>} names it.
	 *
	 * <p>Exists because a mixin can be reported as applied and still leave one of its fields uninitialised: the only
	 * way to tell "Mixin merged this constructor" from "Mixin added the interface and moved on" is to read the bytes
	 * that were defined. {@code -Dforbric.dumpDir} picks the directory; without either property this does nothing.
	 */
	private static void dumpIfAsked(String name, byte[] bytes) {
		String suffix = System.getProperty("forbric.dumpClass");
		if (suffix == null || bytes == null || !name.endsWith(suffix)) return;
		try {
			java.nio.file.Path dir = java.nio.file.Path.of(
					System.getProperty("forbric.dumpDir", System.getProperty("java.io.tmpdir")));
			java.nio.file.Path out = dir.resolve(name.replace('.', '/') + ".class");
			java.nio.file.Files.createDirectories(out.getParent());
			java.nio.file.Files.write(out, bytes);
			ForbricLog.info("[Forbric/Dump] wrote %s (%d bytes)", out, bytes.length);
		} catch (RuntimeException | java.io.IOException failed) {
			ForbricLog.warn("[Forbric/Dump] could not write %s: %s", name, String.valueOf(failed));
		}
	}

	private Class<?> defineEventBusWrapper(String name) {
		if (WRAPPER_OFF) return null;
		try {
			// The eventbus resolves its own classes through the thread context loader (that is also the loader its
			// Class.forName for this wrapper uses), so ask there first and only then through this one.
			Class<?> factory = null;
			ClassLoader context = Thread.currentThread().getContextClassLoader();
			for (ClassLoader candidate : new ClassLoader[] {context, this}) {
				if (candidate == null) continue;
				try {
					factory = Class.forName("net.minecraftforge.eventbus.ModLauncherFactory", false, candidate);
					break;
				} catch (ClassNotFoundException notHere) {
					// next candidate
				}
			}
			if (factory == null) {
				reportWrapperMiss(name, "the eventbus class itself is not visible");
				return null;
			}
			java.lang.reflect.Method pending = factory.getMethod("hasPendingWrapperClass", String.class);
			if (!Boolean.TRUE.equals(pending.invoke(null, name))) {
				reportWrapperMiss(name, "the eventbus is not waiting for this name");
				return null;
			}
			java.lang.reflect.Method process = null;
			for (java.lang.reflect.Method candidate : factory.getMethods()) {
				if (candidate.getName().equals("processWrapperClass") && candidate.getParameterCount() == 2
						&& candidate.getParameterTypes()[0] == String.class) {
					process = candidate;
					break;
				}
			}
			if (process == null) return null;
			Class<?> nodeType = process.getParameterTypes()[1];
			Object node = nodeType.getDeclaredConstructor().newInstance();
			process.invoke(null, name, node);
			ClassLoader asmLoader = nodeType.getClassLoader();
			Class<?> writerType = Class.forName("org.objectweb.asm.ClassWriter", true, asmLoader);
			Class<?> visitorType = Class.forName("org.objectweb.asm.ClassVisitor", true, asmLoader);
			Object writer = writerType.getConstructor(int.class).newInstance(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
			// accept() is declared against ClassVisitor, not ClassWriter: getMethod needs the exact declared type.
			nodeType.getMethod("accept", visitorType).invoke(node, writer);
			byte[] bytes = (byte[]) writerType.getMethod("toByteArray").invoke(writer);
			definePackageIfNeeded(name, null);
			Class<?> defined = define(name, bytes, null);
			ForbricLog.info("[Forbric/EventBus] generated the listener wrapper %s the eventbus asks its launcher for — "
					+ "without it every @SubscribeEvent method on a registered object is silently unregistered", name);
			return defined;
		} catch (Throwable unavailable) {
			reportWrapperMiss(name, String.valueOf(unavailable));
			return null;
		}
	}

	/** One line per distinct reason, so a silent "wrapper still absent" is never the state the log leaves behind. */
	private static void reportWrapperMiss(String name, String reason) {
		if (WRAPPER_MISSES.size() < 3 && WRAPPER_MISSES.add(name + " | " + reason)) {
			ForbricLog.info("[Forbric/EventBus] could not generate the listener wrapper %s: %s — every @SubscribeEvent "
					+ "on that object stays unregistered", name, reason);
		}
	}

	private static final java.util.Set<String> WRAPPER_MISSES =
			java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

	private static final boolean WRAPPER_OFF = "off".equalsIgnoreCase(
			net.forbric.kernel.util.ForbricSwitches.get("forbric.eventBusWrappers", "on"));

	/**
	 * {@code bytes} rewritten so that verifying it resolves no class this loader has yet to define. Reached only for a
	 * class defined while {@code weave} is open on this thread; what it deferred is reported with that weave.
	 */
	private byte[] deferLinkTimeTypes(byte[] bytes, OpenWeave weave, String name) {
		if ("off".equalsIgnoreCase(net.forbric.kernel.util.ForbricSwitches.get(DEFER_LINK_TIME_TYPES, "on"))) return bytes;
		VerifierTypeDeferral.Result result = VerifierTypeDeferral.rewrite(bytes, this::notYetDefined, this::supertypesOf);
		if (!result.changed()) return bytes;
		weave.classes.add(name);
		for (String type : result.deferred()) weave.types.add(type.replace('/', '.'));
		weave.casts += result.casts();
		return result.bytes();
	}

	/** One line per weave that had classes defined inside it whose verification would have defined others. */
	private static void reportDeferrals(OpenWeave weave) {
		ForbricLog.info("[Forbric/Mixin] while Mixin wove %s (it weaves nothing else until that returns, and the first "
				+ "weave is where it builds every config plugin), %d class(es) were defined whose verification could have "
				+ "defined %s, which Mixin would have had to leave unwoven. Those checks now run with the code (%d cast(s)), "
				+ "so those classes are defined later, with their mixins. Deferred in: %s", weave.name, weave.classes.size(),
				abbreviate(weave.types), weave.casts, abbreviate(weave.classes));
	}

	private static String abbreviate(java.util.Collection<String> names) {
		List<String> all = List.copyOf(names);
		return all.size() <= 12 ? all.toString() : all.subList(0, 12) + " and " + (all.size() - 12) + " more";
	}

	/** A class this loader would define from its own jars and has not defined yet. Internal name. */
	private boolean notYetDefined(String internalName) {
		return findLoadedClass(internalName.replace('/', '.')) == null && findResource(internalName + ".class") != null;
	}

	/** The direct supertypes of a class in this loader's own jars, read from its bytes without defining it. */
	private String[] supertypesOf(String internalName) {
		URL resource = findResource(internalName + ".class");
		byte[] bytes = resource == null ? null : read(resource);
		if (bytes == null) return null;
		try {
			org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
			String[] interfaces = reader.getInterfaces();
			String[] all = new String[interfaces.length + 1];
			all[0] = reader.getSuperName();
			System.arraycopy(interfaces, 0, all, 1, interfaces.length);
			return all;
		} catch (RuntimeException unreadable) {
			return null;
		}
	}

	/** The platform runtime carrier this loader serves {@code internalName} from, or null. */
	private LoaderProbePolicy.Family carrierOfClass(String internalName) {
		URL resource = findResource(internalName + ".class");
		return resource == null ? null : familyOfUrl(resource, runtimeJarFamilies);
	}

	/** The cross-platform ancestor edges this loader has defined so far. */
	java.util.List<PlatformAncestorBridges.Bridge> platformAncestorBridges() {
		return ancestorBridges.observed();
	}

	/**
	 * {@code defineClass}, recovering from a RE-ENTRANT definition of the same class on this thread.
	 *
	 * <p>{@link #loadClass} takes the per-name lock and checks {@code findLoadedClass} first, so two threads cannot
	 * race here. One thread can still get in twice: this method's own pipeline runs guest code before the class is
	 * defined. {@code mixinTransformer.apply} on the FIRST game class triggers Mixin's one-shot {@code select()},
	 * which constructs every guest config plugin, and a plugin's constructor or {@code <clinit>} may load anything.
	 * If that graph reaches the class currently being defined, the inner {@code loadClass} re-enters the same
	 * (reentrant) lock, still sees {@code findLoadedClass == null}, and defines it — then this outer call fails with
	 * {@code LinkageError: attempted duplicate class definition}.
	 *
	 * <p>Observed on a 64-mod NeoForge pack: {@code net.neoforged.fml.ModList} is the first class the kernel loads
	 * after Mixin bootstrap ({@code PassiveSeeder.seedNeoForgeModList}), so it is the one that pays. Seeding then
	 * failed, {@code ModList.get()} stayed null, and the client died in {@code Options.<init>} at
	 * {@code ClientHooks.onRegisterKeyMappings} — three steps away, with nothing connecting it back. The trigger is
	 * NOT a plugin that names ModList; none does. It is transitive, which is why it appears only at pack scale.
	 *
	 * <p>The error means the class IS defined by this loader, and the inner definition went through this same
	 * pipeline, so it is the same bytes. Returning it is loss-free and strictly better than failing the caller. The
	 * recovery is logged once per class: it is not an error, but it does mean guest code ran mid-definition, and
	 * that is worth being able to see.
	 */
	private Class<?> define(String name, byte[] bytes, ProtectionDomain domain) {
		dumpIfAsked(name, bytes);
		traceDefine(name);
		ancestorCompositions.verify(name, bytes, path -> {
			try (InputStream input = getGameResourceAsStream(path)) { return input == null ? null : input.readAllBytes(); }
			catch (IOException unavailable) { return null; }
		});
		try {
			Class<?> defined = defineClass(name, bytes, 0, bytes.length, domain);
			DefinedGetterFields.observe(this, name, bytes);
			definitionEvidence.defined(name, bytes);
			net.forbric.kernel.boot.DefinedMethodContracts.observe(this, name, bytes);
			net.forbric.kernel.boot.SharedFinalSourceContracts.observeDefinition(this, name, bytes);
			net.forbric.kernel.mixin.MixinCrossHostPredicateIsland.observeDefinition(name, bytes);
			net.forbric.kernel.mixin.MixinAbsorbedCallbackTransport.observeDefinition(this, name, bytes);
			net.forbric.kernel.mixin.MixinOperationSeamTransport.observeDefinition(this, name, bytes);
			net.forbric.kernel.mixin.FinalMixinApplications.onClassDefined(name, bytes);
			net.forbric.kernel.mixin.SupersededMixins.observeDefinition(this, name, bytes);
			net.forbric.kernel.boot.KernelHudBridge.observeDefinition(name, bytes);
			return defined;
		} catch (LinkageError duplicate) {
			Class<?> already = findLoadedClass(name);
			if (already == null) throw duplicate; // a genuine linkage problem, not re-entrancy
			if (REENTRANT.add(name)) {
				ForbricLog.debug("[Forbric/Loader] %s was defined re-entrantly (guest code loaded it from inside its "
						+ "own transform, most likely a mixin config plugin's construction) — using the definition "
						+ "that already completed", name);
			}
			return already;
		}
	}

	/**
	 * The {@link ProtectionDomain} for a class read out of {@code resource}, or null when it has no jar.
	 *
	 * <p>Classes were defined with no protection domain at all, so {@code SomeClass.class.getProtectionDomain()
	 * .getCodeSource()} answered null for every mod. That is not an exotic call: a mod that ships data next to
	 * its own classes uses it to find its own jar — JourneyMap and spark both do — and a null there is an NPE
	 * inside the mod, blamed on the mod. Sodium's own startup checks read it too, to work out what it was loaded
	 * from.
	 *
	 * <p>The code source is the JAR, not the class entry inside it: {@code jar:file:/x.jar!/a/B.class} becomes
	 * {@code file:/x.jar}, which is the spelling every one of those callers expects to turn back into a path.
	 *
	 * <p>Permissions are left to the loader (the {@code null} permission set plus {@code this}), which is how
	 * {@link URLClassLoader} itself builds them.
	 */
	private ProtectionDomain domainFor(URL resource) {
		String spelling = jarUrlOf(resource);
		if (spelling == null) return null;

		ProtectionDomain cached = domains.get(spelling);
		if (cached != null) return cached;

		try {
			ProtectionDomain built = new ProtectionDomain(
					new CodeSource(new URL(spelling), (java.security.CodeSigner[]) null), null, this, null);
			ProtectionDomain raced = domains.putIfAbsent(spelling, built);
			return raced != null ? raced : built;
		} catch (Throwable t) {
			// A code source is a nicety; failing to build one must not cost the class its definition.
			ForbricLog.debug("[Forbric/Loader] no code source for %s: %s", spelling, String.valueOf(t));
			return null;
		}
	}

	/** The containing jar's URL spelling for a {@code jar:...!/entry} URL, the URL itself otherwise, or null. */
	static String jarUrlOf(URL resource) {
		if (resource == null) return null;
		if (!"jar".equals(resource.getProtocol())) return resource.toString();
		String file = resource.getFile();
		int bang = file.indexOf("!/");
		return bang < 0 ? null : file.substring(0, bang);
	}

	/**
	 * Declares which owned jars belong to exactly one loader family, so {@link LoaderProbePolicy} can answer a
	 * guest's platform probe for the loader that guest was actually loaded as. A universal jar carrying more than one
	 * manifest belongs to the one ecosystem {@code MultiLoaderArbiter} chose for it. Jars absent from the map — the
	 * merged base, the Forge/NeoForge runtime carriers, MC libraries, and any jar declaring no loader at all — are
	 * unowned and see every probe answer yes, as before. Call once, before any class loads.
	 */
	public void setJarFamilies(java.util.Map<java.nio.file.Path, LoaderProbePolicy.Family> byJar) {
		jarFamilies.clear();
		byJar.forEach((jar, family) -> {
			try {
				jarFamilies.put("jar:" + jar.toUri().toURL(), family);   // same spelling findResource will produce
			} catch (java.net.MalformedURLException impossible) {
				// a jar already on this loader's URL list cannot fail to spell itself
			}
		});
	}

	/**
	 * Declares which owned jars are universal — carrying more than one loader's manifest — so their
	 * {@code META-INF/services} files are served as the arbitrated loader would read them. See {@link UniversalJarServices}.
	 */
	public void setUniversalJars(java.util.Collection<java.nio.file.Path> jars) {
		universalJars.clear();
		for (java.nio.file.Path jar : jars) {
			try {
				universalJars.add("jar:" + jar.toUri().toURL());   // setJarFamilies' spelling
			} catch (java.net.MalformedURLException impossible) {
				// a jar already on this loader's URL list cannot fail to spell itself
			}
		}
	}

	/**
	 * Deduplicates resource URLs that reach this loader twice: once from the parent class loader (the JVM's
	 * application classpath already contains the Minecraft libraries) and once from this loader's own URL list
	 * (the same libraries are owned so mods may mix into them). OSHI reads {@code oshi.properties} through the
	 * thread context loader with {@code getResources}, so the duplicate entries made it warn that there was more
	 * than one copy on the classpath. Only identical URL spellings are collapsed; resources from distinct jars
	 * stay distinct.
	 */
	@Override
	public java.util.Enumeration<URL> getResources(String name) throws IOException {
		java.util.Set<String> seen = new java.util.HashSet<>();
		java.util.List<URL> distinct = new java.util.ArrayList<>();
		java.util.Enumeration<URL> all = super.getResources(name);
		while (all.hasMoreElements()) {
			URL resource = all.nextElement();
			if (seen.add(resource.toString())) distinct.add(resource);
		}
		return java.util.Collections.enumeration(distinct);
	}

	/**
	 * A universal jar's services file lists one provider per loader and counts on the foreign ones failing to link;
	 * here they all link, so the file is narrowed to what the jar's arbitrated loader could use. See
	 * {@link UniversalJarServices}.
	 */
	@Override
	public java.util.Enumeration<URL> findResources(String name) throws IOException {
		java.util.Enumeration<URL> found = super.findResources(name);
		if (universalJars.isEmpty() || !name.startsWith(UniversalJarServices.PREFIX) || !UniversalJarServices.enabled()) return found;
		java.util.List<URL> served = new java.util.ArrayList<>();
		while (found.hasMoreElements()) {
			URL resource = found.nextElement();
			String url = resource.toString();
			int bang = url.indexOf("!/");
			String jar = bang < 0 ? null : url.substring(0, bang);
			LoaderProbePolicy.Family owner = jar == null || !universalJars.contains(jar) ? null : jarFamilies.get(jar);
			served.add(owner == null ? resource : UniversalJarServices.serve(resource, name, owner, internal -> {
				try (java.io.InputStream in = new URL(jar + "!/" + internal + ".class").openStream()) {
					return in.readAllBytes();
				} catch (IOException absent) {
					return null;
				}
			}));
		}
		return java.util.Collections.enumeration(served);
	}

	/**
	 * The loader family of the jar {@code binaryName} is being defined from, or {@code null} if it is unowned —
	 * the merged base, a runtime carrier, an MC library, a jar declaring no loader, or a kernel class. A universal jar
	 * answers the ecosystem {@code MultiLoaderArbiter} chose for it.
	 */
	public LoaderProbePolicy.Family familyOfClass(String binaryName) {
		return classFamilies.get(binaryName);
	}

	/**
	 * The loader family of the jar this loader WILL read {@code binaryName} from, or {@code null} when that jar is
	 * unowned (see {@link #setJarFamilies}) or no jar has the class.
	 *
	 * <p>{@link #familyOfClass} cannot answer this for a transformer that edits what Mixin sees. It is filled in as a
	 * class is DEFINED, and Mixin's view ({@link #getPreMixinClassBytes}) runs the same chain first -- for a mixin
	 * class, the only time, since a mixin class is never defined. Fabric's environment stripping is the case: asking by
	 * definition, it would leave every mixin class unstripped and Mixin would merge the client-only handlers Fabric
	 * removes. This makes the same lookup both paths make, so both get the same answer.
	 *
	 * <p>The superseded-jar fallback mirrors {@link #tryDefineGameClass}; a superseded jar lost arbitration and is in
	 * no family, so what it serves answers {@code null}. The lookup is a {@code findResource}, so callers ask only
	 * about the few classes that need it.
	 */
	public LoaderProbePolicy.Family familyOfResource(String binaryName) {
		if (jarFamilies.isEmpty() && runtimeJarFamilies.isEmpty()) return null;
		String path = binaryName.replace('.', '/') + ".class";
		URL resource = findResource(path);
		if (resource == null) resource = rescueResource(path);
		if (resource == null) return null;
		LoaderProbePolicy.Family family = familyOfUrl(resource);
		return family != null ? family : familyOfUrl(resource, runtimeJarFamilies);
	}

	/**
	 * Records a jar a loader's own launcher API put on the classpath after boot as that loader's, for
	 * {@link #familyOfResource} only.
	 *
	 * <p>Fabric's {@code FabricLauncher.addToClassPath} is the case: Knot runs its transformer, environment stripping
	 * included, over every class it loads from such a jar, so the strip has to know the jar is Fabric's. CustomSkinLoader's
	 * Fabric bootstrap adds its common jar this way.
	 *
	 * <p>Deliberately NOT {@link #familyOfClass}: that answer bakes loader probes, and a runtime jar has always seen
	 * every probe answer yes here. Nothing in the sweep packs needs that to change, so it does not.
	 */
	public void addRuntimeJarFamily(java.nio.file.Path jar, LoaderProbePolicy.Family family) {
		try {
			runtimeJarFamilies.put("jar:" + jar.toUri().toURL(), family);   // setJarFamilies' spelling
		} catch (java.net.MalformedURLException impossible) {
			// the caller has just added this same path as a URL
		}
	}

	/**
	 * Records the family of the jar a freshly defined class came from. Only single-family jars are in the map, so an
	 * unowned origin simply records nothing.
	 */
	private void rememberOrigin(String name, URL resource) {
		LoaderProbePolicy.Family family = familyOfUrl(resource);
		if (family != null) classFamilies.put(name, family);
	}

	/** The family of the jar a {@code jar:file:/…/x.jar!/a/B.class} URL points into, or {@code null}. */
	private LoaderProbePolicy.Family familyOfUrl(URL resource) {
		return familyOfUrl(resource, jarFamilies);
	}

	private static LoaderProbePolicy.Family familyOfUrl(URL resource,
			java.util.Map<String, LoaderProbePolicy.Family> families) {
		String url = resource.toString();
		int bang = url.indexOf("!/");
		return bang < 0 ? null : families.get(url.substring(0, bang));
	}

	// Owned single-family jars, keyed by "jar:file:…!"-prefix; and the per-class answer derived from them.
	private final ConcurrentHashMap<String, LoaderProbePolicy.Family> jarFamilies = new ConcurrentHashMap<>();
	// The owned jars that carry more than one loader's manifest, same keys. See setUniversalJars.
	private final java.util.Set<String> universalJars = ConcurrentHashMap.newKeySet();
	// Jars a launcher API added after boot, same keys; consulted by familyOfResource only (see addRuntimeJarFamily).
	private final ConcurrentHashMap<String, LoaderProbePolicy.Family> runtimeJarFamilies = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, LoaderProbePolicy.Family> classFamilies = new ConcurrentHashMap<>();

	// Classes synthesized by a transformer rather than read from a jar, keyed by binary name.
	private final ConcurrentHashMap<String, byte[]> generatedClasses = new ConcurrentHashMap<>();

	// Cache of jar path -> Manifest so the package version/vendor attributes are read once per jar.
	private final ConcurrentHashMap<String, Manifest> manifestCache = new ConcurrentHashMap<>();
	/** Classes recovered from a re-entrant definition; reported once each. See {@link #define}. */
	private static final java.util.Set<String> REENTRANT = ConcurrentHashMap.newKeySet();

	/**
	 * {@code -Dforbric.traceClassDefine=<binary name>[,<binary name>…]} — the classes to dump a stack for the first
	 * time this loader defines one.
	 *
	 * <p>Read ONCE. {@link #define} is the hottest path in the loader — thousands of classes a boot — and
	 * {@code System.getProperty} goes through a synchronized {@code Hashtable}, so reading it per definition would
	 * put a global lock in front of every class the game loads to serve a switch that is off.
	 */
	private static final java.util.Set<String> TRACE_DEFINE = traceDefineTargets();

	/** Names already dumped, so a class defined twice reports once. Empty and untouched while tracing is off. */
	private static final java.util.Set<String> TRACED = ConcurrentHashMap.newKeySet();

	static java.util.Set<String> traceDefineTargets() {
		String want = System.getProperty("forbric.traceClassDefine");
		if (want == null || want.isBlank()) return java.util.Set.of();

		java.util.Set<String> targets = new java.util.LinkedHashSet<>();
		for (String raw : want.split(",")) {
			String name = raw.trim();
			if (!name.isEmpty()) targets.add(name);
		}
		return java.util.Set.copyOf(targets);
	}

	/**
	 * Logs a stack trace the first time one of {@link #TRACE_DEFINE} is defined.
	 *
	 * <p>For one question, which keeps coming back: WHO loaded this class, and why so early? Mixin answers
	 * "target … was loaded too early" and names neither the caller nor the moment. The load is almost never
	 * direct — a guest mixin config plugin's constructor, or a {@code <clinit>} reached from one, pulls in a graph
	 * whose verification drags a supertype along, and the class is defined before its own mixin config has been
	 * prepared. The stack is the only thing that names the actual chain; it is how the Iris plugin's
	 * {@code ServiceLoader} lookup was found sitting under {@code net.minecraft.world.level.BlockGetter}.
	 */
	private static void traceDefine(String name) {
		if (TRACE_DEFINE.isEmpty() || !TRACE_DEFINE.contains(name) || !TRACED.add(name)) return;

		ForbricLog.warn("[Forbric/Trace] defining %s — stack follows", name);
		for (StackTraceElement frame : new Throwable().getStackTrace()) {
			ForbricLog.warn("[Forbric/Trace]     at %s", frame);
		}
	}

	private static final Manifest NO_MANIFEST = new Manifest();

	/**
	 * Defines the class's package with the owning jar's manifest attributes (spec/impl title, version, vendor),
	 * so e.g. {@code Package.getImplementationVersion()} answers — genuine FML reads it (ForgeVersion's
	 * {@code <clinit>} throws "invalid environment" on a null version). The kernel's equivalent of the old
	 * substrate's package-manifest patch.
	 */
	private void definePackageIfNeeded(String className, URL classResource) {
		int dot = className.lastIndexOf('.');
		if (dot < 0) return;
		String pkg = className.substring(0, dot);
		if (getDefinedPackage(pkg) != null) return;

		Manifest man = manifestFor(classResource);
		Attributes main = man == NO_MANIFEST ? null : man.getMainAttributes();
		Attributes perPkg = man == NO_MANIFEST ? null : man.getAttributes(pkg.replace('.', '/') + "/");
		try {
			definePackage(pkg,
					attr(perPkg, main, Attributes.Name.SPECIFICATION_TITLE),
					attr(perPkg, main, Attributes.Name.SPECIFICATION_VERSION),
					attr(perPkg, main, Attributes.Name.SPECIFICATION_VENDOR),
					attr(perPkg, main, Attributes.Name.IMPLEMENTATION_TITLE),
					attr(perPkg, main, Attributes.Name.IMPLEMENTATION_VERSION),
					attr(perPkg, main, Attributes.Name.IMPLEMENTATION_VENDOR),
					null);
		} catch (IllegalArgumentException alreadyDefined) {
			// race: another thread defined it — fine.
		}
	}

	private static String attr(Attributes perPkg, Attributes main, Attributes.Name name) {
		String v = perPkg == null ? null : perPkg.getValue(name);
		if (v == null && main != null) v = main.getValue(name);
		return v;
	}

	/** Manifest of the jar containing {@code jar:file:...!/...} resource; cached per jar. NO_MANIFEST if none. */
	private Manifest manifestFor(URL classResource) {
		if (classResource == null || !"jar".equals(classResource.getProtocol())) return NO_MANIFEST;
		String spec = classResource.getFile();
		int bang = spec.indexOf("!/");
		if (bang < 0) return NO_MANIFEST;
		String jarSpec = spec.substring(0, bang); // file:/path/to.jar
		return manifestCache.computeIfAbsent(jarSpec, js -> {
			try {
				String filePath = js.startsWith("file:") ? new java.io.File(java.net.URI.create(js)).getPath() : js;
				try (JarFile jf = new JarFile(filePath)) {
					Manifest m = jf.getManifest();
					return m == null ? NO_MANIFEST : m;
				}
			} catch (Exception e) {
				return NO_MANIFEST;
			}
		});
	}
}

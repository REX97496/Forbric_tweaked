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

package net.forbric.kernel.mixin;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.platform.container.ContainerHandleURI;
import org.spongepowered.asm.launch.platform.container.IContainerHandle;
import org.spongepowered.asm.logging.ILogger;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.IMixinTransformerFactory;
import org.spongepowered.asm.service.IAdviceProvider;
import org.spongepowered.asm.service.IClassBytecodeProvider;
import org.spongepowered.asm.service.IClassProvider;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.IFeatureValidator;
import org.spongepowered.asm.service.IMixinAuditTrail;
import org.spongepowered.asm.service.IMixinInternal;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.ITransformer;
import org.spongepowered.asm.service.ITransformerProvider;
import org.spongepowered.asm.util.ReEntranceLock;

import net.fabricmc.api.EnvType;

import net.forbric.kernel.classloading.ForbricClassLoader;
import net.forbric.kernel.util.ForbricLog;

/**
 * The kernel IS the Mixin service — the sovereign successor to Fabric Loader's {@code MixinServiceKnot} and to
 * ModLauncher's service, with no loader beneath it.
 *
 * <p>Mixin discovers this through {@code META-INF/services/org.spongepowered.asm.service.IMixinService} on the
 * BOOT classpath, so this class (and the whole {@code net.forbric.kernel.mixin} package) is parent-loaded, while
 * every class it hands Mixin comes from the one {@link ForbricClassLoader}. Bytecode is always served
 * <em>pre</em>-mixin: serving woven bytes would make the weaver re-weave its own output.
 *
 * <p>The two config-rewriting mechanisms below are carried over from the old weld's substrate patches (0007/0008),
 * where they were proven necessary. They exist because guest mixins are written against <i>vanilla</i> bytecode
 * while the merged base is vanilla+Forge+NeoForge byte-merged, so an anchor a mixin expects may have moved. They
 * are first-class kernel logic here rather than a patch on someone else's loader — and both are off unless the
 * corresponding system property names a config, so the default is strict, unrelaxed Mixin behaviour.
 */
public final class ForbricMixinService
		implements IMixinService, IClassProvider, IClassBytecodeProvider, ITransformerProvider, IClassTracker {
	/**
	 * Report every misfitting injection instead of silently skipping it. Read once: Mixin reads configs during
	 * bootstrap, and a mid-run flip would give an inconsistent picture.
	 */
	private static final boolean DIAGNOSTICS = Boolean.getBoolean("forbric.mixinDiagnostics");

	private static volatile ForbricClassLoader gameLoader;

	/** Temporary: how many mixin class reads still get the byte-level diagnostic. */
	private static final java.util.concurrent.atomic.AtomicInteger MIXIN_BYTES_PROBE = new java.util.concurrent.atomic.AtomicInteger(6);
	private static volatile EnvType envType = EnvType.SERVER;
	private static volatile IMixinTransformer transformer;

	private final ReEntranceLock lock = new ReEntranceLock(1);

	/** The side Mixin prepares configs for: which of a config's {@code client}/{@code server} arrays is applied. */
	public static EnvType side() {
		return envType;
	}

	/** Points the service at the transforming loader + side. Must be called before {@code MixinBootstrap.init()}. */
	public static void bind(ForbricClassLoader loader, EnvType side) {
		gameLoader = loader;
		ADAPTER_CLASS_CACHE.clear();
		envType = side;
		NativeGameReferences.bind(loader);
	}

	/** The weaver Mixin handed us via {@link #offer}, or {@code null} before bootstrap. */
	public static IMixinTransformer getTransformer() {
		return transformer;
	}

	private static ForbricClassLoader loader() {
		ForbricClassLoader l = gameLoader;
		if (l == null) throw new IllegalStateException("ForbricMixinService used before bind()");

		return l;
	}
	/** Late structural plans register against their derived target, never a table of target names. Both bytecode
	 * views share the loader's generation, so an in-flight old adapter reader cannot republish stale bytes. */
	public static boolean registerBeforeDefinition(String target,Runnable registration){java.util.Objects.requireNonNull(registration);String binary=target.replace('/','.');ForbricClassLoader current=loader();return current.registerBeforeDefinition(binary,()->{try{registration.run();}finally{ADAPTER_CLASS_CACHE.remove(binary.replace('.','/')+".class");}});}
	/** Preflight and the actual weaver must see the same offered callback transport. */
	static byte[] absorbedCallbacksAsLoaded(byte[] bytes, java.util.function.Function<String,byte[]> resource) {
		if(gameLoader==null||bytes==null)return bytes;
		ClassNode source=new ClassNode();new ClassReader(bytes).accept(source,ClassReader.EXPAND_FRAMES);
		int changed=MixinAbsorbedCallbackTransport.adapt(source,owner->{byte[] current=resource.apply(owner+".class");return current==null?null:MixinFit.parse(current);},
			owner->NativeGameReferences.reference(MixinStubRebind.ecosystemOf(source.name),owner),loader());
		changed+=MixinOperationSeamTransport.adapt(source,owner->{byte[] current=resource.apply(owner+".class");return current==null?null:MixinFit.parse(current);},NativeGameReferences::reference,loader());
		if(changed==0)return bytes;org.objectweb.asm.ClassWriter out=new org.objectweb.asm.ClassWriter(0);source.accept(out);return out.toByteArray();
	}

	// --- IMixinService ---

    /** Claims a complete original callback group against the actual current caller/bridge contract before config removal. */
    public static boolean registerSourceCallbacks(ClassNode source) {
        if(source==null||!MergedBaseMixinCompat.sourceMayBeClaimed(source.name))return false;
        try { return net.forbric.kernel.boot.LootSourceCallbacks.offer(loader(),source,ForbricMixinService::readAdapterClass); }
        catch(RuntimeException unavailable){ForbricLog.debug("[Forbric/Mixin] original callback group remains unclaimed: %s",unavailable.toString());return false;}
    }

	/**
	 * {@code "Forbric"} to Mixin, the kernel and anything else without a platform of its own; to a mod's code, and to
	 * unowned code such as a bundled library that a mod's code drives, the name the mod's platform's service reports.
	 * See {@link MixinPlatformIdentity}.
	 */
	@Override
	public String getName() {
		return MixinPlatformIdentity.serviceName();
	}

	@Override
	public boolean isValid() {
		return true;
	}

	@Override
	public void prepare() {
	}

	@Override
	public MixinEnvironment.Phase getInitialPhase() {
		return MixinEnvironment.Phase.PREINIT;
	}

	@Override
	public void offer(IMixinInternal internal) {
		if (internal instanceof IMixinTransformerFactory) {
			transformer = ((IMixinTransformerFactory) internal).createTransformer();
		}
	}

	@Override
	public void init() {
	}

	@Override
	public void beginPhase() {
	}

	@Override
	public void checkEnv(Object bootSource) {
	}

	@Override
	public ReEntranceLock getReEntranceLock() {
		return lock;
	}

	@Override
	public IClassProvider getClassProvider() {
		return this;
	}

	@Override
	public IClassBytecodeProvider getBytecodeProvider() {
		return this;
	}

	@Override
	public ITransformerProvider getTransformerProvider() {
		return this;
	}

	@Override
	public IClassTracker getClassTracker() {
		return this;
	}

	@Override
	public IMixinAuditTrail getAuditTrail() {
		return null;
	}

	@Override
	public IFeatureValidator getFeatureValidator() {
		return IFeatureValidator.ALLOW_ALL;
	}

	@Override
	public IAdviceProvider getAdviceProvider() {
		return IAdviceProvider.GENERIC;
	}

	@Override
	public Collection<String> getPlatformAgents() {
		return Collections.singletonList("org.spongepowered.asm.launch.platform.MixinPlatformAgentDefault");
	}

	@Override
	public IContainerHandle getPrimaryContainer() {
		try {
			URL source = ForbricMixinService.class.getProtectionDomain().getCodeSource().getLocation();
			return new ContainerHandleURI(source.toURI());
		} catch (Throwable t) {
			throw new IllegalStateException("cannot resolve the kernel's own code source for Mixin", t);
		}
	}

	@Override
	public Collection<IContainerHandle> getMixinContainers() {
		return Collections.emptyList();
	}

	@Override
	public String getSideName() {
		return envType.name();
	}

	@Override
	public MixinEnvironment.CompatibilityLevel getMinCompatibilityLevel() {
		return MixinEnvironment.CompatibilityLevel.JAVA_8;
	}

	@Override
	public MixinEnvironment.CompatibilityLevel getMaxCompatibilityLevel() {
		return MixinEnvironment.CompatibilityLevel.JAVA_25;
	}

	@Override
	public ILogger getLogger(String name) {
		return new ForbricMixinLogger(name);
	}

	// --- IClassProvider ---

	@Override
	public URL[] getClassPath() {
		// Mixin only used this to find itself, and the kernel reports a correct CodeSource in getPrimaryContainer.
		return new URL[0];
	}

	@Override
	public Class<?> findClass(String name) throws ClassNotFoundException {
		return loader().loadClass(name);
	}

	@Override
	public Class<?> findClass(String name, boolean initialize) throws ClassNotFoundException {
		return Class.forName(name, initialize, loader());
	}

	@Override
	public Class<?> findAgentClass(String name, boolean initialize) throws ClassNotFoundException {
		return Class.forName(name, initialize, ForbricMixinService.class.getClassLoader());
	}

	// --- IClassBytecodeProvider ---

	/** @deprecated Mixin's legacy accessor; it declares only IOException, so a miss returns null rather than throwing. */
	@Deprecated
	public byte[] getClassBytes(String name, String transformedName) throws IOException {
		return loader().getPreMixinClassBytes(name);
	}

	public byte[] getClassBytes(String name, boolean runTransformers) throws ClassNotFoundException, IOException {
		byte[] bytes = loader().getPreMixinClassBytes(name);
		if (bytes == null) throw new ClassNotFoundException(name);

		return bytes;
	}

	@Override
	public ClassNode getClassNode(String name) throws ClassNotFoundException, IOException {
		return getClassNode(name, true);
	}

	@Override
	public ClassNode getClassNode(String name, boolean runTransformers) throws ClassNotFoundException, IOException {
		return getClassNode(name, runTransformers, 0);
	}

	@Override
	public ClassNode getClassNode(String name, boolean runTransformers, int readerFlags)
			throws ClassNotFoundException, IOException {
		ClassNode node = new ClassNode();
		byte[] classBytes = getClassBytes(name, runTransformers);
		if (DIAGNOSTICS && MIXIN_BYTES_PROBE.decrementAndGet() > 0) {
			String raw = new String(classBytes, java.nio.charset.StandardCharsets.ISO_8859_1);
			ForbricLog.info("[Forbric/Diag] mixin %s: %d bytes, carries class_2591=%s", name, classBytes.length,
					raw.contains("class_2591"));
		}
		new ClassReader(classBytes).accept(node, readerFlags);
		// The one seam MixinInfo.loadMixinClass reads a mixin through: a retarget plan the adapter remembered for
		// this mixin is applied to the node Mixin receives, never to jar bytes.
		MixinRetarget.applyRemembered(name, node);
		// …and a single-point injector compiled with an array-valued `at` (another Mixin fork's shape) is given the
		// shape this Mixin declares, before MixinExtras' pre-apply transformer casts it.
		MixinAtShape.normalise(node);
		MixinCarrierCallbackAdapters.adapt(node, this::mergedBaseNodeWithCode);
		MixinBlockQueryAdapters.adapt(node, this::mergedBaseNodeWithCode);
		MixinBlockInteractionAdapters.adapt(node, this::mergedBaseNodeWithCode);
		MixinBreathingCallbackAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinEntitySoundCallbackAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinHudContextAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricRegistrySyncMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// Fabric networking's payload-codec wrappers target the two-argument codec the merged base replaced with
		// NeoForge's four-argument one; the kernel installs the same provider on that call, so the wrappers are dead.
		FabricNetworkingMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricRegistryLoaderMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricRegistryInitializationMixinAdapter.adapt(node, this::mergedBaseNode);
		FabricFreezeHookMixinAdapter.adapt(node, this::mergedBaseNode);
		FabricCreativePagerMixinAdapter.adapt(node, this::mergedBaseNode);
		KernelClientHookMixinAnchors.adapt(node, this::mergedBaseNodeWithCode);
		MixinGuiItemCaptureAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinCameraRollAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and a redirect of a vanilla call the carrier replaced at the same place, whose handler only conditions it,
		// forwards the carrier's call there instead.
		ReplacedCallRedirects.adapt(node, this::mergedBaseNodeWithCode);
		// …and an ordinal counted on a vanilla call the carrier makes fewer times names the occurrence it kept.
		ThinnedCallOrdinals.adapt(node, this::mergedBaseNodeWithCode);
		// …and a locals capture that would throw an Error no handler sees is made to skip and warn instead.
		MixinLocalsCapture.soften(node);
		// …and an injection point naming a call the surviving carrier gave extra parameters is pointed at the
		// longer call, for the injectors whose handler does not describe that call's arguments.
		MixinAtWidenedCall.widen(node, this::mergedBaseNodeWithCode);
		// …and an injection point on a call the kernel relocated out of its method (MinecraftForge's ItemStack.useOn)
		// selects the one-call relay that now makes it.
		MixinRelocatedCall.adapt(node, this::mergedBaseNodeWithCode);
		// …and an injection point on a call the surviving carrier replaced with a same-shaped call under another
		// name (NeoForge's ShaderInstance reads its id with ResourceLocation.parse where vanilla called
		// ResourceLocation.withDefaultNamespace) names the carrier's call, proved from its own code.
		MixinRenamedCall.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-item-api-v1's four enchanting redirects, written against Enchantment.canEnchant/isPrimaryItem,
		// redirect the stack-side check NeoForge's patch put in those hosts instead (supportsEnchantment /
		// canApplyAtEnchantingTable), with the handler wrapped so its canBeEnchantedWith call still runs.
		FabricItemApiMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-item-api-v1's remainder redirects, written against Item.hasRecipeRemainder/getRecipeRemainder,
		// redirect the stack-level hasCraftingRemainingItem/getCraftingRemainingItem the merged recipe loop and
		// brewing stand call instead; the handlers whose call no longer exists are dropped.
		FabricItemRemainderMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and any structurally proven @WrapOperation whose call the carrier reordered or widened is wrapped, so it binds
		// to the merged call and its handler still receives the arguments it was written for (never a @Redirect: it
		// would replace the carrier's call).
		MixinWrapOperationShim.adapt(node, this::mergedBaseNodeWithCode);
		// A redirected collection source follows only a proved copy-prefix into a pure stream composition.
		MixinCollectionSourceAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// A copied shared value is preserved at the same proved result consumer, never replaced by a live value.
		MixinSharedResultTransport.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		// A default predicate is transported only while its actual virtual dispatch and final body remain proved.
		MixinDefaultPredicateAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinDefaultPredicateTransport.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		MixinReturnDecorationAdapter.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		MixinDefaultCallbackTransport.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		MixinNativePredicateSeam.adapt(node, this::mergedBaseNodeWithCode,
				owner -> NativeGameReferences.reference(MixinStubRebind.ecosystemOf(node.name), owner));
		MixinAbsorbedCallbackTransport.adapt(node, this::mergedBaseNodeWithCode,
			owner -> NativeGameReferences.reference(MixinStubRebind.ecosystemOf(node.name), owner), loader());
		MixinOperationSeamTransport.adapt(node, this::mergedBaseNodeWithCode,NativeGameReferences::reference,loader());
		MixinSharedPredicateSeam.adapt(node, this::mergedBaseNodeWithCode,
				owner -> NativeGameReferences.reference(MixinStubRebind.ecosystemOf(node.name), owner),
				owner -> {
					ClassNode original = NativeGameReferences.reference(net.forbric.api.Ecosystem.NEOFORGE, owner);
					return original != null ? original : NativeGameReferences.runtime(net.forbric.api.Ecosystem.NEOFORGE, owner);
				});
		MixinCrossHostPredicateIsland.adapt(node, this::mergedBaseNodeWithCode,
				owner -> NativeGameReferences.reference(MixinStubRebind.ecosystemOf(node.name), owner),
				ForbricMixinService::registerBeforeDefinition);
		MixinPredicateDelegateAdapter.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		MixinResourceContinuationAdapter.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		MixinUnusedArgumentObserverAdapter.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		MixinNullableCompositeCallback.adapt(node, MixinStubRebind.ecosystemOf(node.name), this::mergedBaseNodeWithCode);
		MixinDecodeScopeAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and a Fabric mod's wrap of vanilla's is(Items.SHEARS) also answers the carrier's canPerformAction(SHEARS_*)
		// that replaced it in six merged bodies (BCLib's tag-based shears), with the carrier's answer as its original.
		MixinShearsRelay.adapt(node, this::mergedBaseNodeWithCode);
		// …and a target whose NUMBER the merge gave to a carrier's anonymous class is moved to where vanilla's
		// body went. Before the twin pass: the class this lands on may itself have a renamed twin.
		MixinAnonymousRetarget.retarget(node, this::mergedBaseHas);
		// …and a target the byte merge had to rename gets its twin added, because the merged code that runs
		// instantiates the renamed copy and the mixin names only the vanilla one.
		MixinMergedTwin.addTwins(node, MixinMergedTwin.enabled() ? this::mergedBaseHas : binary -> false);
		// …and an @Inject handler written for the other ecosystem's shape of the one surviving target is wrapped,
		// so it still receives the values it asked for rather than failing the whole mixin class — on the pruner's
		// record, or on the census of lambdas whose captures a carrier patch reordered (wover-events' WorldLoader hook).
		MixinHandlerShim.adapt(node, this::mergedBaseNode);
		InsertedLambdaArgumentShim.adapt(node, this::mergedBaseNodeWithCode);
		// …and a name-only @Inject selector that Mixin would bind to the other ecosystem's overload, declared first,
		// is pinned to the one overload its handler fits, instead of failing the whole mixin class on the first one;
		// whatever still cannot bind is explained rather than left as "Invalid descriptor". After the shim, never
		// before it: a diagnosis for something that is about to be repaired is a false alarm.
		MixinOverloadPin.pin(node, this::mergedBaseNode);
		// …and a bare "<init>" selector on a field @WrapOperation binds the first declared constructor, which on a
		// carrier that added an overload is the delegating one and has no point (Sodium's two SpriteContentsMixin
		// transparency/mipmap wraps bound the 4-arg delegator; originalImage is written by the 5-arg Forge one).
		MixinConstructorAnchorPin.pin(node, this::mergedBaseNodeWithCode);
		// …and fabric-entity-events-v1's 1.21.1 sleep handlers name the pre-merge sleep bodies: LivingEntity's
		// wake-up lambda moved to lambda$stopSleeping$12 and every @At target is still Yarn-spelled, so the anchors
		// are resolved and the selectors moved before FabricEntityMixinAnchors converts the two calls NeoForge
		// replaced (BlockState.setBedOccupied / getBedOrientation).
		FabricEntitySleepMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-data-generation-api-v1's TagProviderMixin names a bare lambda$run$5 that the merge kept twice
		// (NeoForge's five-argument instance lambda beside MinecraftForge's static three-argument one) with Yarn
		// @At spellings, while AllCraftingRecipeJsonBuildersMixin selects the Yarn offerTo name the four recipe
		// builders no longer declare; the refmap answers both and the handlers are moved before Mixin resolves them.
		FabricDataGenMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricEntityMixinAnchors.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-lifecycle-events-v1's client WorldChunkMixin redirects Map.remove under a slice that starts at
		// createBlockEntity, while the merged LevelChunk.getBlockEntity removes the stale block entity before it and
		// the pending-NBT remove after it; the redirect is widened to the first remove (ordinal 0) only after measuring
		// that shape in the host.
		FabricLifecycleMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricEnchantmentMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricServerLanguageMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricMiningMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricBlockBreakMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-screen-handler-api-v1's three ServerPlayer handlers name the vanilla 1-arg openMenu overload,
		// which NeoForge's patch turned into a delegate; the body they anchor on lives in openMenu(MenuProvider,
		// Consumer), so the selector and @At targets move there and the Consumer argument is added to the handler.
		FabricScreenHandlerMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-screen-api-v1's BeforeRender/AfterRender wrapper anchors on Screen.renderWithTooltip, which the
		// merged GameRenderer.render no longer calls — NeoForge's patch routes the screen render through
		// ClientHooks.drawScreen(Screen, GuiGraphics, int, int, float), the same receiver+arguments the wrapper already
		// takes, so the @At target moves there (only when the vanilla call is gone and the hook call is unique).
		FabricScreenApiMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and a locals-capturing @Inject handler whose captured types are in scope at the point but not as the
		// prefix Mixin compares against (a carrier local sits in between, or the order moved) is wrapped so the
		// outer handler takes the real in-scope prefix and hands the inner one the values it named, in its order.
		MixinCapturedLocalsShim.adapt(node, this::mergedBaseNodeWithCode);
		FabricClientMixinAnchors.adapt(node, this::mergedBaseNodeWithCode);
		FabricSoundMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-content-registries-v0's two fuel @Redirects target calls to getFuel() inside
		// isFuel/getBurnDuration that the merged base replaced with ForgeHooks.getBurnTime; both
		// handlers are dropped while fuelTimeMapHook (which enriches getFuel()) stays attached.
		FabricContentRegistriesMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-rendering-fluids-v1's FluidRendererMixin has five handlers anchored on calls
		// (isNeighborSameFluid, BlockState.getBlock) and a field read (waterOverlay) that the merged
		// LiquidBlockRenderer.tesselate no longer has; only those five dead handlers are dropped, while
		// onHeadRender, onResourceReloadReturn and modTintColor stay and the tesselate shim supplies
		// Fabric sprites and tint through KernelFabricFluids.
		FabricRenderingFluidsMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinSpriteLoaderCallbackAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricFluidFlowMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinFluidInteractionAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinKeyActionAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinStructurePlacementAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricSectionCompilerMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-renderer-indigo's SectionBuilderMixin names the 4-arg compile delegate for its setup @Inject,
		// its RETURN @Inject and its render @Redirect; the body and the 10-arg renderBatched call are in the 5-arg
		// compile(SectionPos, RenderChunkRegion, VertexSorting, SectionBufferBuilderPack, List) overload.
		FabricIndigoSectionBuilderMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-block-api-v1's ChunkSectionMixin redirects BlockState.isAir in LevelChunkSection.setBlockState
		// (merged calls isEmpty, whose NeoForge default is the same AIR/CAVE_AIR/VOID_AIR check), while its
		// LivingEntityMixin injects into the dead LivingEntity.trapdoorUsableAsLadder and is re-pointed at the live
		// TrapDoorBlock.isLadder(BlockState, LevelReader, BlockPos, LivingEntity) that CommonHooks.isLivingOnLadder calls.
		FabricBlockApiMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-particles-v1's ParticleManagerAccessor asks for an Int2ObjectMap factories field the merged
		// ParticleEngine no longer has (providers is a Map keyed by Identifier; the factory registry already goes
		// through ParticleEngine.register), and its BlockDustParticleMixin ends a @ModifyVariable slice at
		// BlockState.is(Block), which the merged TerrainParticle constructor replaced with
		// IClientBlockExtensions.of(state).areBreakingParticlesTinted(state, level, pos).
		FabricParticlesMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-rendering-v1's ShaderProgramMixin.modifyId wraps Identifier.ofVanilla in the 3-arg
		// ShaderInstance constructor, which NeoForge turned into a delegate that already calls ResourceLocation.parse
		// (namespace-preserving, minecraft default); wrapping that argument would run the handler on an uninitialized
		// this (measured VerifyError) and read name before the 4-arg constructor assigns it — the dead handler and
		// its unused @Shadow name field are dropped.
		FabricShaderProgramMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-recipe-api-v1's IngredientMixin wraps the getCodec(false).xmap call vanilla built
		// Ingredient.CONTENTS_STREAM_CODEC from; NeoForge replaced that expression with an anonymous
		// new Ingredient$1(), so the handler is dropped and KernelFabricIngredients.wrap(...) (inserted by
		// FabricIngredientCodecTransformer before the putstatic) carries Fabric's custom-ingredient wire form.
		FabricRecipeIngredientMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-resource-loader-v0's ServerConfigurationNetworkHandlerMixin modifies the argument of
		// SynchronizeRegistriesTask.<init> inside startConfiguration()V, which NeoForge split so the constructor
		// lives in runConfiguration()V (called from handlePong) and takes a LayeredRegistryAccess.
		FabricResourceLoaderMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-object-builder-api-v1's two dead handlers go: disableVanillaCheck redirected the
		// DefaultedRegistry.stream() scan that NeoForge removed from EmeraldsForVillagerTypeItem's constructor,
		// and HangingSignEditScreenMixin.init wrapped Identifier.ofVanilla where the merged constructor already
		// builds the texture as ResourceLocation.parse(woodType.name() + ".png").withPrefix(...).
		FabricObjectBuilderMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and Curios' MixinEnchantedCountIncreaseFunction @ModifyVariable asks for the enchantment level in slot 5,
		// but merged EnchantedCountIncreaseFunction.run stores getEnchantmentLevel's int result in slot 4 (slot 5 is
		// the LivingEntity/float), so its optional injection skipped; the index moves to 4.
		CuriosEnchantedCountMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-item-api-v1's RegistryLoaderMixin @WrapOperation wraps MutableRegistry.add inside
		// RegistryDataLoader.loadElementFromResource, which NeoForge replaced with Optional.ifPresentOrElse over a
		// lambda whose capture omits the Resource; the dead handler is dropped and
		// FabricEnchantmentRegistryTransformer's KernelFabricEnchantments.lookupConsumer call carries the hook.
		FabricItemRegistryLoaderMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-block-view-api-v2's ChunkRendererRegionBuilderMixin @Inject pair names the vanilla 2-arg
		// RenderRegionCache.createRegion, which NeoForge's patch turned into a delegate; the body (the @Local(ordinal=1)
		// ChunkInfo loop call to renderChunk and the final RETURN) is in createRegion(Level, SectionPos, boolean), so
		// the selector and the call target move there and the boolean is added to both handlers' outer wrapper.
		FabricBlockViewMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and fabric-model-loading-api-v1's ModelLoaderBakerImplMixin wraps a call inside bake(ResourceLocation,
		// ModelState), which NeoForge turned into a delegate; the body with bakeUncached(UnbakedModel, ModelState,
		// Function) lives in the 3-arg bake, so the selector/target move there and the handler gains the Function
		// argument (also added to its Operation.call bundle).
		FabricModelLoadingMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		FabricBlockStateCodecMixinAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinPlayerWorldCallbackAdapter.adapt(node, this::mergedBaseNodeWithCode);
		MixinFluidReactionAdapter.adapt(node, this::mergedBaseNodeWithCode);
		// …and an @Inject anchored on a call the merged body makes through a subtype of the same method
		// (Decoder.parse → Codec.parse: lithostitched's Fabric load predicates) moves to that one call.
		MixinSubtypeOwnerRetarget.adapt(node, this::mergedBaseNodeWithCode);
		// …and an injector written for vanilla's signature of a method nothing in the merged game calls any more moves to
		// the overload the carrier added in its place, still handed vanilla's arguments (LiquidBounce's X-Ray face test on
		// ModelBlockRenderer.shouldRenderFace, which NeoForge gave the block's position). After the pin: a pinned selector
		// spells vanilla's descriptor, and this reads both forms.
		MixinTwinRebind.adapt(node, this::mergedBaseNodeWithCode);
		// …and, LAST, a Fabric mod's injector that Mixin still binds to a carrier's delegating stub moves to the method
		// carrying the body — Mixin binds a name-only selector to the FIRST declared overload, which is that stub.
		// Last so every specific adapter above has had its say: FabricEntityMixinAnchors moves fabric-api's elytra
		// check onto NeoForge's gliding attribute read, and a rebind first would have changed the selector it matches.
		MixinStubRebind.adapt(node, this::mergedBaseNodeWithCode);
		// …and a NeoForge or MinecraftForge mod's TAIL on a method whose early returns the kernel restored keeps every
		// return its own loader's folded body sent there. After the rebind: it reads the injector's final target.
		MixinNativeTail.adapt(node, this::mergedBaseNodeWithCode);
		// …and an @Inject the adapter found Mixin would reject outright ("Invalid descriptor", which fails the whole mixin)
		// is taken out, after every adapter above has had its say and only while the same rule still says so of this
		// node, so the rest of the mixin applies. Before remember: the ledger must not expect a handler that is gone. With
		// code: the rule asks whether the injector's @At finds a point in the method its name binds.
		net.forbric.kernel.transform.GuestInjectorPruner.pruneRefused(node,
				(mixin, handler) -> MixinFit.stillRejected(mixin, handler, this::mergedBaseNodeWithCode));
		// …and an @Shadow field whose name the target answers to neither directly nor through a refmap row is bound
		// to the one field of its type the target does have, instead of Mixin refusing the whole mixin for it. This
		// has to run BEFORE the leftover guard below: a handler that reads its own @Shadow field is spelled
		// field_19419 until this line renames it, so guarding first would read that reference as an unmapped member
		// and leave out a handler that works. Measured on the cold boot that introduced the guard: 3 handlers in 2
		// mixins were dropped for exactly that reason (ServerPlayNetworkHandlerMixin.field_28962/28963 and
		// GameRuleCommandVisitorMixin.field_19419), every one of them a field this call then bound.
		MixinShadowFieldBind.bind(node, this::mergedBaseNode);
		// …and when the target does declare the member but under a TYPE a Forge/NeoForge patch re-typed, the field is
		// re-typed to the base's shape and its one read moved onto that shape. Measured: vanilla 1.21.1 keeps
		// BlockColors' providers in an IdMapper, both patched copies keep them in a Map, and fabric-rendering-v1's
		// BlockColorsMixin/ItemColorsMixin shadow the IdMapper — so Mixin refused both mixins and the whole fabric
		// colour API stayed uninitialised on this base.
		MixinRetypedShadowBind.bind(node, this::mergedBaseNode);
		// An accessor names its member too, and a name the base spells differently refuses the whole accessor mixin
		// — so the same rule runs on the annotations that carry a name of their own.
		MixinAccessorRebind.bind(node, this::mergedBaseNode);
		// …and a handler whose own body STILL calls a member spelled the intermediary way is left out here rather
		// than at first use: no official-mapped base declares method_1234 or field_567, so attaching the handler moves
		// the NoSuchMethodError into game time. Before remember, so the ledger does not expect a handler that is gone.
		// The test reads the handler's own body, not a record of what the rewrite happened to miss, so a cold and a
		// warm boot answer it identically.
		MixinUnmappedMemberHandlers.leaveOut(node);
		FinalMixinApplications.remember(node);
		// The call sites its injectors take, as they will apply: a raw post-Mixin patch of another mod that finds one
		// gone is reported as a contention between the two (ContendedCallSites), not arbitrated.
		ContendedCallSites.remember(node);
		// …and, after remember has the author's own counts, an injector-level require/allow on a relaxed guest mixin
		// stops being able to abandon the whole target class: the mod is reported, the class is defined.
		if (!DIAGNOSTICS) MixinLocalsCapture.softenRequirements(node, ForbricMixinService::allOwnersRelaxed);

		return node;
	}

	/**
	 * The merged base's node for {@code internalName}, or null when it cannot be read.
	 *
	 * <p>Read through the same pre-mixin bytes the twin check uses, and parsed with {@code SKIP_CODE}: only the
	 * member list is wanted, and a target class is often one of the biggest in the game.
	 */
	private ClassNode mergedBaseNode(String internalName) {
		return mergedBaseNode(internalName, ClassReader.SKIP_CODE);
	}

	/**
	 * The same node WITH instructions, for the rules that have to look at call sites.
	 *
	 * <p>{@link MixinAtWidenedCall} cannot be answered from declarations: the merge kept vanilla's short
	 * {@code CustomPacketPayload.codec} beside the carrier's long one, and the question is which of them the
	 * code actually calls.
	 */
	private ClassNode mergedBaseNodeWithCode(String internalName) {
		return mergedBaseNode(internalName, 0);
	}

	private ClassNode mergedBaseNode(String internalName, int flags) {
		try {
			byte[] bytes = loader().getPreMixinClassBytes(internalName.replace('/', '.'));
			if (bytes == null) return null;
			ClassNode target = new ClassNode();
			new ClassReader(bytes).accept(target, flags);
			return target;
		} catch (Throwable absent) {
			return null;
		}
	}

	/** Whether the merged base (or any owned jar) carries {@code binary}. Bytes only — the class is not loaded. */
	private boolean mergedBaseHas(String binary) {
		try {
			return loader().getPreMixinClassBytes(binary) != null;
		} catch (Throwable absent) {
			return false;
		}
	}

	// --- IClassTracker ---

	@Override
	public void registerInvalidClass(String className) {
	}

	@Override
	public boolean isClassLoaded(String className) {
		return loader().isClassLoadedByName(className);
	}

	@Override
	public String getClassRestrictions(String className) {
		return "";
	}

	// --- ITransformerProvider (the kernel owns its pipeline; Mixin delegates nothing) ---

	@Override
	public Collection<ITransformer> getTransformers() {
		return Collections.emptyList();
	}

	@Override
	public Collection<ITransformer> getDelegatedTransformers() {
		return Collections.emptyList();
	}

	@Override
	public void addTransformerExclusion(String name) {
	}

	// --- resources: mixin config JSON, with the merged-base compatibility rewrites ---

	@Override
	public InputStream getResourceAsStream(String name) {
		InputStream in = loader().getGameResourceAsStream(name);
		if (in == null) return null;

		if(isMixinConfigName(name))MergedBaseMixinCompat.discoverAll(ForbricMixinService::readGameResource);
		boolean relax = isRelaxedConfig(name);
		List<String> named = suppressedMixinsFor(name);
		List<String> drop = new ArrayList<>(named);
		// The general guest-mixin adapter needs the config's own bytes to enumerate its mixins, so it runs below
		// after the JSON is read (only for things that look like mixin configs — not every resource on the path).
		boolean scanForOwned = isMixinConfigName(name) && KernelGuestMixinAdapter.enabled();
		if (!relax && drop.isEmpty() && !scanForOwned) return in;

		try (InputStream source = in) {
			byte[] bytes = source.readAllBytes();
			String json = new String(bytes, StandardCharsets.UTF_8);
			MixinCompatibility.rememberOriginalConfig(name, bytes);
            MergedBaseMixinCompat.discover(name,bytes,ForbricMixinService::readGameResource);
            named=suppressedMixinsFor(name);drop=new ArrayList<>(named);
			if (drop.contains("*")) {
				// "-Dforbric.suppressMixins=<config>:*" turns a whole config off. Needed where every mixin in it
				// contributes to the same contract and one of them cannot apply: fabric-loot-api-v3's builder
				// @Shadow fields do not exist on the merged base, and the sibling that DID apply calls
				// FabricLootTableBuilder.pools(), which is implemented by the mixin that could not apply and
				// therefore throws UnsupportedOperationException("Implemented via mixin") during level load.
				drop.remove("*");
				for (String each : mixinsDeclaredIn(json)) {
					if (!drop.contains(each)) drop.add(each);
				}
			}

			if (scanForOwned) {
				// Derive, from THIS config, the mixins that target a Forge/NeoForge-owned merged class — the general
				// form of MergedBaseMixinCompat's hand-listed renderer/pipeline entries. Each mixin class is a game
				// resource resolvable through the same loader, so no separate mod-jar inventory is needed.
				// The raw resource is the merged base before the transform chain: what tells a target the owning mod's
				// platform lacks too from one the chain removed; the serving jar's members digest is what tells whether
				// the shipped table speaks for that base at all (NativeAbsentTargets).
				for (String owned : KernelGuestMixinAdapter.unfitMixins(name, bytes,
						r -> readAdapterClass(r), envType, ForbricMixinService::readGameResource,
						ForbricMixinService::servingBase)) {
					if (!drop.contains(owned)) drop.add(owned);
				}
			}
			// A mixin that reaches a guest class which still names a member in intermediary spelling cannot run:
			// attaching it only moves the failure to the first execution, where the cause is nowhere in the stack.
			// Measured: this is what took the integrated server down with NoSuchMethodError for
			// MinecraftServer.method_3773()I from ServerLoginNetworkAddon.sendCompressionPacket, reached through
			// ServerLoginNetworkHandlerMixin - before the refmap fix that mixin never attached, so the broken call
			// never ran. Refusing it here keeps the handler counted as unattached, which is the honest state.
			// Measured, not acted on: a guest class can still hold a member name the table has no row for, and a
			// mixin that reaches one of them fails at first use rather than at attach time. Dropping such a mixin was
			// tried and made things worse: it also drops the mixins that IMPLEMENT an interface the remaining code
			// still calls, which turned a NoSuchMethodError inside fabric's login addon into an AbstractMethodError
			// from net.minecraft.network.Connection.disconnectAddon three minutes later. The residue is reported in
			// the [Forbric/Remap] summary line instead, and the cure belongs in the namespace table.
			for (String declared : mixinsDeclaredIn(json)) {
				if (drop.contains(declared)) continue;
				String internal = internalNameOf(json, declared);
				if (internal == null) continue;
				String reaching = reachesAClassStillSpeakingIntermediary(internal);
				if (reaching == null) continue;
				ForbricLog.debug("[Forbric/Mixin] %s from %s reaches %s, which still names %s in intermediary"
						+ " spelling; it will fail at first use, not here", declared, name, reaching,
						net.forbric.kernel.remap.GuestJarRemap.leftoverMembersOf(reaching));
			}
			if (!named.isEmpty()) {
				java.util.Map<String, String> sources = new java.util.LinkedHashMap<>();
				for (String mixin : named) sources.put(mixin, suppressionSource(name, mixin));
				KernelGuestMixinAdapter.reportNamedSuppressions(name, bytes, sources, r -> readAdapterClass(r), envType);
			}

			if (!relax && drop.isEmpty()) {
				SERVED.put(name, bytes);
				return new ByteArrayInputStream(bytes);
			}

			if (relax) {
				// Three independent relaxations, each for a different way a guest mixin meets the merged base:
				//
				//   injectors.defaultRequire -> 0   an injection point whose anchor the byte-merge removed
				//                                   (Bootstrap.bootStrap no longer calls wrapStreams()) soft-skips.
				//   overwrites.requireAnnotations -> false   an @Overwrite byte-identical to a Forge-added method.
				//   required -> false               a mixin that cannot APPLY at all — a callback whose descriptor
				//                                   no longer matches, an @Accessor for a retyped field — is
				//                                   dropped with a warning instead of aborting the launch. This is
				//                                   the only lever for apply-time failures: defaultRequire governs
				//                                   the injection *check*, which never runs if apply throws first.
				//
				// Per-injection require/expect annotations still win, so a mixin that declares its own hard
				// requirement still fails loudly. The mixin ADAPTER (M7) is the real fix; this is v1 parity.
				//
				// DIAGNOSTICS (-Dforbric.mixinDiagnostics): keep the injection requirements STRICT so every
				// misfitting injection is reported, while still setting required=false so the launch survives to
				// collect them all. Mixin itself stays silent about a relaxed, non-matching injection; the final
				// class audit emits a WARN with its owner, handler and target instead (FinalMixinApplications).
				String beforeRelaxing = json;
				boolean loosenedInjections = false;
				if (!DIAGNOSTICS) {
					String loosened = json.replaceAll("(\"requireAnnotations\"\\s*:\\s*)true", "$1false")
							.replaceAll("(\"defaultRequire\"\\s*:\\s*)\\d+", "$10");
					loosenedInjections = !loosened.equals(json);
					json = loosened;
				}

				String withoutRequired = json.replaceAll("(\"required\"\\s*:\\s*)true", "$1false");
				boolean droppedRequirement = !withoutRequired.equals(json);
				json = withoutRequired;

				// A fourth lever: compatibilityLevel, clamped to the level Mixin is ALREADY on.
				//
				// MixinEnvironment.setCompatibilityLevel disassembles to exactly one path to its throw —
				// `if_acmpeq` on (requested, current) skips it, `ifne` on CompatibilityLevel.isSupported() skips it,
				// and everything else reaches `athrow`. The second of those cannot be reasoned about: this jar's
				// isSupported() disassembles to a constant `return true`, yet the level is refused, so whatever the
				// runtime dispatches to is not that. The FIRST condition is solid and needs no theory: when a config
				// asks for the level Mixin already holds, the comparison matches and the check is never reached.
				//
				// That is why this rewrites to MixinEnvironment.getCompatibilityLevel() rather than to a constant
				// like JAVA_21. A constant would be a guess about what the runtime accepts; the current level is
				// what it already holds, which is the one value the branch is measured to tolerate.
				//
				// Stated plainly, this is a WORKAROUND that lets the launch proceed, not a repair: fabric-api 0.161
				// ships this config asking for JAVA_25, and something below it cannot establish that level. The
				// underlying refusal is still unfixed and is still reported by the guardrail in KernelMixinBootstrap
				// if it ever fires again.
				java.util.regex.Matcher declaredLevel =
						java.util.regex.Pattern.compile("(\"compatibilityLevel\"\\s*:\\s*)\"([^\"]*)\"").matcher(json);
				boolean clampedLevel = false;
				if (declaredLevel.find()) {
					String asked = declaredLevel.group(2);
					// LOWERED ONLY TO MAX_SUPPORTED, NEVER TO WHATEVER Mixin happens to be on.
					//
					// This read getCompatibilityLevel() first and that was a bug with a long tail. That call
					// returns the level Mixin currently holds, which at this point is its JAVA_8 default, so all
					// sixty fabric configs had their "compatibilityLevel": "JAVA_25" rewritten to "JAVA_8". Mixin
					// then refused fourteen mixin classes at MixinInfo$State.validateClassFeatures — "Unsupported
					// mixin, ... requires ..." — because a class compiled for Java 25 cannot be declared as a
					// JAVA_8 mixin. One of those was fabric-registry-sync-v0's MappedRegistryMixin, the mixin that
					// makes MappedRegistry implement ListenableRegistry; without it
					// ListenableRegistry.get(BuiltInRegistries.BLOCK) threw "Unsupported registry: minecraft:block"
					// out of Blocks.<clinit>, and that crash read as a completely different problem for eight
					// rounds of investigation.
					//
					// The ceiling is the honest bound: a config may not ask for more than the runtime supports, and
					// MAX_SUPPORTED is exactly that — raised by the kernel to JAVA_25 to match what it declares
					// through getMaxCompatibilityLevel(). Clamping to it leaves an in-range request untouched and
					// never turns a Java 25 config into a Java 8 one.
					String ceiling = MixinEnvironment.CompatibilityLevel.MAX_SUPPORTED.name();
					// A name Mixin does not recognise is not this code's business: valueOf throws, and an
					// uncaught throw here would take out the whole relaxation pass — one malformed
					// "compatibilityLevel" in one mod turning into a failed launch with no explanation. Mixin
					// itself will reject the config with its own message, which names the config; that is a
					// better report than this stack, and it is not this file's to pre-empt.
					MixinEnvironment.CompatibilityLevel askedLevel = null;
					try {
						askedLevel = MixinEnvironment.CompatibilityLevel.valueOf(asked);
					} catch (IllegalArgumentException notALevel) {
						ForbricLog.warn("[Forbric/Mixin] %s declares compatibilityLevel \"%s\", which Mixin does not"
								+ " define — left untouched for Mixin to judge", name, asked);
					}
					if (askedLevel != null && askedLevel.ordinal() > MixinEnvironment.CompatibilityLevel.MAX_SUPPORTED.ordinal()) {
						json = declaredLevel.replaceFirst("$1\"" + java.util.regex.Matcher.quoteReplacement(ceiling) + "\"");
						clampedLevel = true;
					}
				}

				// Told at INFO, once per config, and naming WHICH lever moved — never at debug.
				//
				// This used to be a single debug line saying only "relaxed <config>", which meant a player running
				// with the default log level had their mod's mixins turned optional without being told, and an
				// author reading the log could not tell "your injectors may now miss" from "your config no longer
				// aborts the launch" — three different relaxations announced as one word. This project has been
				// criticised for exactly this shape: making a failure go away quietly and calling it fixed. The
				// relaxation itself stays, because a required mixin whose target the byte-merge changed would
				// otherwise abort the launch on a base its author never saw; being able to SEE it is the part
				// that was missing.
				if (droppedRequirement || loosenedInjections || clampedLevel) {
					StringBuilder what = new StringBuilder();
					if (droppedRequirement) what.append("required:true -> false (this config no longer aborts the launch)");
					if (loosenedInjections) {
						if (what.length() > 0) what.append("; ");
						what.append("injection requirements -> 0 (a point whose anchor the merge moved may skip"
								+ " without a word; -Dforbric.mixinDiagnostics keeps them strict so the final"
								+ " class audit reports each one)");
					}
					if (clampedLevel) {
						if (what.length() > 0) what.append("; ");
						what.append("compatibilityLevel -> ").append(MixinEnvironment.getCompatibilityLevel().name())
								.append(" (the level Mixin is already on, so this config's own request is not"
										+ " checked against it — a workaround for a refusal whose cause is still"
										+ " unknown, reported so it is never mistaken for a repair)");
					}
					ForbricLog.info("[Forbric/Mixin] relaxed %s for merged-base compatibility: %s [config %d -> %d bytes]",
							name, what, beforeRelaxing.length(), json.length());
				}
			}

			for (String mixin : drop) {
				// Remove one named mixin from the config's mixins/client/server arrays, leaving the mod's other
				// mixins to apply. Needed for a mixin that applies cleanly but breaks at RUNTIME on the merged base.
				String token = Pattern.quote("\"" + mixin + "\"");
				json = json.replaceAll(",\\s*" + token, "")
						.replaceAll(token + "\\s*,", "")
						.replaceAll(token, "");
				ForbricLog.info("[Forbric/Mixin] suppressed mixin %s from %s", mixin,
						MixinConfigOwners.describe(name));
				DROPPED.add(mixin);
			}

			byte[] served = json.getBytes(StandardCharsets.UTF_8);
			SERVED.put(name, served);
			return new ByteArrayInputStream(served);
		} catch (IOException e) {
			throw new RuntimeException("Forbric: failed rewriting mixin config " + name, e);
		}
	}

	/** Each config as {@link #getResourceAsStream} last served it to Mixin, after the kernel's drops. */
	private static final java.util.Map<String, byte[]> SERVED = new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Simple names of every mixin this service removed from a config. Mixin then answers a request for such a class
	 * with {@code IllegalClassLoadError: Illegal classload request for accessor mixin … The mixin is missing}, and a
	 * mod that merely REFERENCES the accessor (fabric-data-attachment-api-v1's {@code AttachmentChange.<clinit>} does)
	 * loses its whole entrypoint to it. The loader asks here first and defines the class unchanged instead.
	 */
	/**
	 * The first guest class this mixin's own bytecode reaches that still names a member in intermediary spelling.
	 *
	 * <p>Read from the mixin's constant pool through ASM rather than by text: a mixin names the classes it calls, so
	 * a type or field or method owner is exactly the question being asked. Null when the mixin reaches none of them,
	 * which is every mixin of every jar that was rewritten completely.
	 *
	 * <p>Walks the tree rather than subclassing {@code ClassVisitor}: the boot half of this module compiles against
	 * the ASM surface it declares (ClassReader, ClassNode), and a visitor subclass was rejected there as not
	 * overriding anything.
	 */
	private static String reachesAClassStillSpeakingIntermediary(String mixinInternal) {
		java.util.Set<String> leftovers = net.forbric.kernel.remap.GuestJarRemap.classesStillSpeakingIntermediary();
		if (leftovers.isEmpty()) return null;
		byte[] bytes = readGameResource(mixinInternal + ".class");
		if (bytes == null) return null;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (method.instructions == null) continue;
			for (org.objectweb.asm.tree.AbstractInsnNode insn = method.instructions.getFirst(); insn != null;
					insn = insn.getNext()) {
				String reached = null;
				if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call) {
					reached = call.owner;
				} else if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field) {
					reached = field.owner;
				} else if (insn instanceof org.objectweb.asm.tree.TypeInsnNode type) {
					reached = type.desc;
				}
				if (reached != null && leftovers.contains(reached)) return reached;
			}
		}
		return null;
	}

	private static final java.util.Set<String> DROPPED = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/** True when this service removed the mixin with this binary name (or its outermost simple name) from a config. */
	public static boolean wasDropped(String binaryName) {
		if (DROPPED.isEmpty() || binaryName == null) return false;
		int dot = binaryName.lastIndexOf('.');
		String simple = dot < 0 ? binaryName : binaryName.substring(dot + 1);
		return DROPPED.contains(simple) || DROPPED.contains(simple.substring(simple.lastIndexOf('$') + 1));
	}

	/**
	 * The JSON Mixin read for {@code config}: what was served when this service rewrote or inspected it, the resource
	 * itself when it passed through untouched, null when there is neither.
	 */
	public static byte[] servedConfig(String config) {
		byte[] served = SERVED.get(config);
		return served != null ? served : readGameResource(config);
	}

	/** {@link #readAdapterClass}, for a pass that judges mixins after Mixin has prepared the configs. */
	public static java.util.function.Function<String, byte[]> adapterResource() {
		return ForbricMixinService::readAdapterClass;
	}

	/** Reads a game resource ({@code some/pkg/Name.class}) to its bytes, or null. */
	private static byte[] readGameResource(String resourcePath) {
		try (InputStream in = loader().getGameResourceAsStream(resourcePath)) {
			if (in != null) return in.readAllBytes();
		} catch (IOException e) {
			// fall through to the jar that serves the entry
		}
		return readFromServingJar(resourcePath);
	}

	/**
	 * The jar entry behind a resource the game loader does not hand out.
	 *
	 * <p>{@link #readGameResource} used to stop at the loader's resource view, and that view is not every entry in
	 * every game jar: {@code net/minecraft/server/commands/GameRuleCommand$1.class} is in the merged base but not in
	 * it as a game resource, and a mixin refmap sits at a guest jar's root, where the game has no business looking.
	 * Both are exactly what the guest-mixin gate needs — the first to judge an {@code @Shadow} field against the real
	 * anonymous class, the second to follow the target a mixin's own refmap redirects it to — so read them from the
	 * jar the loader says serves them.
	 */
	/**
	 * The jar the loader finds {@code mixinInternal + ".class"} in, so a pass at mixin-apply time can read that
	 * guest's own refmap rows. Null when the loader does not see the class as a jar entry.
	 */
	static java.nio.file.Path jarOfMixinClass(String mixinInternal) {
		try {
			java.net.URL url = loader().findResource(mixinInternal + ".class");
			return url == null ? null : NativeAbsentTargets.servingJar(url);
		} catch (RuntimeException unavailable) {
			return null;
		}
	}

	private static byte[] readFromServingJar(String resourcePath) {
		String entry = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
		java.net.URL url = loader().findResource(entry);
		if (url != null) {
			java.nio.file.Path jar = NativeAbsentTargets.servingJar(url);
			if (jar != null) {
				byte[] direct = readEntry(jar, entry);
				if (direct != null) return direct;
			}
		}
		// The loader's resource lookup does not answer for every entry its jars hold: measured for
		// net/minecraft/server/commands/GameRuleCommand$1.class, which is in the merged base yet findResource
		// answered null — and a guest jar's mixin refmap sits at the jar root, where nothing looks. Both are what
		// the guest gate needs, so ask the jars this loader owns directly.
		for (java.net.URL each : loader().getURLs()) {
			if (!"file".equals(each.getProtocol())) continue;
			java.nio.file.Path candidate;
			try {
				candidate = java.nio.file.Path.of(each.toURI());
			} catch (java.net.URISyntaxException | RuntimeException notAFile) {
				continue;
			}
			if (!java.nio.file.Files.isRegularFile(candidate)) continue;
			byte[] found = readEntry(candidate, entry);
			if (found != null) {
				if (Boolean.getBoolean("forbric.probeMixinResources") && PROBED.add(entry))
					ForbricLog.info("[Forbric/Mixin] resource '%s' came from %s — the loader's own lookup did not answer it",
							entry, candidate.getFileName());
				return found;
			}
		}
		byte[] outerJar = readFromTheJarOfTheOuterClass(entry);
		if (outerJar != null) return outerJar;
		return probeResource(entry, url == null ? "findResource answered null and no owned jar holds it" : "no owned jar holds it", url);
	}

	/**
	 * The entry as read from the jar that holds the class enclosing it.
	 *
	 * <p>Measured on the 1.21.1 merged base: {@code findResource} answers for a top-level class and answers null for
	 * its anonymous inner class, so {@code net/minecraft/server/commands/GameRuleCommand$1.class} was unreadable while
	 * {@code GameRuleCommand.class} was not. An inner class always ships in the jar of its outer class, and the outer
	 * name is the part before the last {@code $} — so walk the enclosure chain until the loader answers, then read the
	 * inner entry from that jar.
	 */
	private static byte[] readFromTheJarOfTheOuterClass(String entry) {
		String name = entry.endsWith(".class") ? entry.substring(0, entry.length() - ".class".length()) : entry;
		for (int guard = 0; guard < 8; guard++) {
			int dollar = name.lastIndexOf('$');
			if (dollar < 0) return null;
			name = name.substring(0, dollar);
			java.net.URL outer = loader().findResource(name + ".class");
			if (outer == null) continue;
			java.nio.file.Path jar = NativeAbsentTargets.servingJar(outer);
			if (jar == null) continue;
			byte[] found = readEntry(jar, entry);
			if (found != null) {
				if (Boolean.getBoolean("forbric.probeMixinResources") && PROBED.add(entry))
					ForbricLog.info("[Forbric/Mixin] resource '%s' came from %s, the jar of its enclosing class %s",
							entry, jar.getFileName(), name);
				return found;
			}
		}
		return null;
	}

	private static byte[] readEntry(java.nio.file.Path jar, String entry) {
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
			java.util.zip.ZipEntry found = zip.getEntry(entry);
			if (found == null) return null;
			try (InputStream in = zip.getInputStream(found)) {
				return in.readAllBytes();
			}
		} catch (IOException | RuntimeException unreadable) {
			return null;
		}
	}

	/** -Dforbric.probeMixinResources: say why a resource stayed unreadable, once per path. */
	private static byte[] probeResource(String entry, String why, java.net.URL url) {
		if (Boolean.getBoolean("forbric.probeMixinResources") && PROBED.add(entry))
			ForbricLog.info("[Forbric/Mixin] resource '%s' unreadable — %s%s", entry, why,
					url == null ? "" : " (" + url + ")");
		return null;
	}

	private static final java.util.Set<String> PROBED = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * The members digest of the jar that serves {@code owner} ({@link NativeAbsentTargets#membersDigest}), the same jar
	 * {@link #readGameResource} reads it from — the merged base, or for a class of Minecraft's own libraries
	 * ({@code com/mojang/brigadier}, DataFixerUpper) that library's jar — or null when none of the game loader's jars
	 * does. Each jar is read once: the first ask reads every class in vanilla's packages there (about a quarter of a
	 * second for the merged base), and only an injector whose every target is already missing asks at all.
	 */
	private static String servingBase(String owner) {
		java.nio.file.Path jar = NativeAbsentTargets.servingJar(loader().findResource(owner + ".class"));
		if (jar == null) return null;
		String digest = BASE_DIGESTS.computeIfAbsent(jar, read -> {
			try {
				return NativeAbsentTargets.membersDigest(read);
			} catch (IOException | RuntimeException unreadable) {
				return "";
			}
		});
		return digest.isEmpty() ? null : digest;
	}

	private static final java.util.Map<java.nio.file.Path, String> BASE_DIGESTS = new java.util.concurrent.ConcurrentHashMap<>();

	/** Cache for {@link #readAdapterClass}: ~70 configs re-request the same merged targets. */
	private record AdapterClass(ForbricClassLoader loader,ForbricClassLoader.BytecodeGeneration generation,byte[] bytes){}
	private static final java.util.Map<String, AdapterClass> ADAPTER_CLASS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
	private static final byte[] NOT_FOUND = new byte[0];

	/**
	 * The class bytes {@link KernelGuestMixinAdapter} resolves mixin anchors against.
	 *
	 * <p>This MUST serve post-transform-chain bytes, not raw jar bytes: the chain both ADDS members (
	 * {@code ForbricMergedBaseCompatTransformer.addMissingForgeKeyMappingLookupInitializer} installs the
	 * {@code PUTSTATIC} for {@code KeyMapping.MAP}, which {@code merge-conflicts.txt} lists as "read but never
	 * initialized") and REMOVES them ({@code dropInterfaceDefaultShadowingOverrides} deletes methods across
	 * {@code net/minecraft/client/gui/**}). Resolving against the raw jar would judge the mixin against bytecode
	 * that never reaches Mixin — the orphaned-field check in particular would report a false hazard on
	 * {@code KeyMapping.MAP}.
	 *
	 * <p>Falls back to the raw resource for a MIXIN's own class, which is not a game class and so is not transformed.
	 */
	private static byte[] readAdapterClass(String resourcePath) {
		String className=resourcePath.endsWith(".class")?resourcePath.substring(0,resourcePath.length()-6).replace('/','.'):null;
		String path=className==null?resourcePath:className.replace('.','/')+".class";
		for(;;){ForbricClassLoader current=loader();var generation=className==null?null:current.bytecodeGeneration(className);
			AdapterClass cached=ADAPTER_CLASS_CACHE.get(path);
			if(cached!=null&&cached.loader==current&&java.util.Objects.equals(cached.generation,generation)&&current==gameLoader&&(className==null||current.isBytecodeGenerationCurrent(className,generation)))return cached.bytes==NOT_FOUND?null:cached.bytes;
			byte[] bytes=null;
			if(className!=null){try{bytes=current.getPreMixinClassBytes(className);}catch(Throwable notAGameClass){bytes=null;}}
			if(bytes==null){try(InputStream input=current.getGameResourceAsStream(path)){bytes=input==null?null:input.readAllBytes();}catch(IOException unavailable){bytes=null;}}
			if(current!=gameLoader||className!=null&&!current.isBytecodeGenerationCurrent(className,generation))continue;
			AdapterClass entry=new AdapterClass(current,generation,bytes==null?NOT_FOUND:bytes);ADAPTER_CLASS_CACHE.put(path,entry);
			if(current!=gameLoader||className!=null&&!current.isBytecodeGenerationCurrent(className,generation)){ADAPTER_CLASS_CACHE.remove(path,entry);continue;}
			if(bytes!=null&&className!=null){ClassNode source=new ClassNode();new ClassReader(bytes).accept(source,ClassReader.EXPAND_FRAMES);if(MergedBaseMixinCompat.sourceMayBeClaimed(source.name))net.forbric.kernel.boot.LootSourceCallbacks.offer(current,source,ForbricMixinService::readAdapterClass);}
			if(current==gameLoader&&(className==null||current.isBytecodeGenerationCurrent(className,generation)))return bytes;
			ADAPTER_CLASS_CACHE.remove(path,entry);
		}
	}

	/** Whether {@code name} looks like a mixin config file — the only resources the owned-target scan should read. */
	private static boolean isMixinConfigName(String name) {
		int slash = name.lastIndexOf('/');
		String file = slash >= 0 ? name.substring(slash + 1) : name;
		return file.endsWith(".mixins.json")
				|| file.endsWith(".mixin.json")
				|| (file.startsWith("mixins.") && file.endsWith(".json"));
	}

	/**
	 * Mixin entries to drop from config {@code configName}: the built-in {@link MergedBaseMixinCompat} list plus
	 * anything named by {@code -Dforbric.suppressMixins} (csv of {@code configName:MixinEntry}), MINUS anything
	 * named by {@code -Dforbric.keepMixins}. Neither a config name nor a mixin entry contains a colon.
	 *
	 * <p>{@code keepMixins} subtracts last, and it has to. {@link MergedBaseMixinCompat#KEPT_MIXINS} documents that
	 * knob as "the inverse of {@code SUPPRESSED_MIXINS}", but until this method honoured it the only thing it could
	 * actually override was {@link KernelGuestMixinAdapter}'s DERIVED auto-suppression — so an attempt to re-test a
	 * hand-pinned entry (measured on {@code jade.mixins.json:FogRendererMixin}) changed nothing at all, and looked
	 * from the log exactly like the mixin having been tried and re-suppressed. Doc and behaviour disagreeing is the
	 * bug; a knob that silently no-ops on half its documented surface is worse than not having it, because it
	 * answers a measurement question with a wrong answer instead of an error. The blunt {@code
	 * -Dforbric.mergedBaseCompat=off} stays the way to drop the whole list at once.
	 */
	/**
	 * Whole guest mixin configs the 1.21.1 line turns off, each with the measurement that forced it. This is a
	 * shipped policy, not a debug knob: a player starts the game from a launcher that passes no -Dforbric.* flags,
	 * and every one of these was found by opening a world and reading the crash report.
	 */
	private static final java.util.Map<String, String> DISABLED_GUEST_CONFIGS;
	static {
		java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
		m.put("fabric-loot-api-v2.mixins.json",
				"LootTableBuilderMixin's @Shadow field LootTable$Builder.field_949 is not in the merged base, so the"
						+ " builder interface kept its \"Implemented via mixin\" stubs and reloading loot tables threw");
		// fabric-loot-api-v3 was turned off here for the same reason as v2. Re-measured on Round 195 and no longer
		// off: the two readings it rested on have both changed. Its builder mixins' @Shadow fields are named `pools`,
		// `functions`, `entries`, `conditions` in the jar this kernel serves (the class rewriter mapped them), and the
		// merged base declares exactly those; and its accessor names a field (`LootTable.randomSequenceId`) the merge
		// re-typed, which MixinAccessorRebind now points at the one field of that shape (`randomSequence`). What the
		// config is worth is whether the loot bridge starts firing REPLACE/MODIFY, not whether the entry reads well.
		// fabric-data-attachment-api-v1 was turned off here because "AttachmentTargetImpl's stubs are completed by
		// an UNFIT mixin: chunk load threw 'Implemented via mixin' from fabric_shouldTryToSync". Re-measured on
		// Round 208 and no longer off, because that reading has changed and the entry was doing damage of its own:
		// the config is served again (keepMixins override, then the shipped default), `Implemented via mixin` occurs
		// 0 times in a full boot, and ClientConnectionMixin — the mixin that makes Connection implement
		// SupportedAttachmentsClientConnection — now applies. Its absence was not cosmetic: fabric's attachment-sync
		// reply threw ClassCastException("Connection cannot be cast to SupportedAttachmentsClientConnection") on the
		// server thread, and the integrated server kicked the client about 90 seconds after world entry. Three boots
		// in a row dropped that way (Round 199 05:27:24, Round 206 09:10:56, Round 207 10:40:33); with this config
		// served the client stayed in the world past four minutes, and the loss it costs is 5 more reported
		// unattached handlers (52 across 19 mods -> 57 across 21) while landing 4 more declared repairs (131 -> 135).
		// A player who wants the old behaviour back can still ask for it:
		// -Dforbric.suppressMixins=fabric-data-attachment-api-v1.mixins.json:*,fabric-data-attachment-api-v1.client.mixins.json:*
		// fabric-lifecycle-events-v1 and its client half were turned off here because "ServerWorldMixin/ChunkHolderMixin
		// apply only partially, so ServerLevel never received its LoadedChunksCache and the first chunk load threw
		// ClassCastException". Re-measured on Round 248 and no longer off: WorldMixin now targets Level and implements
		// LoadedChunksCache there, the configs are served by default, a cold boot enters the world (joined, 1000+ ticks,
		// mean 49.9ms/tick) and shuts down cleanly with no ClassCastException. The anchors that still do not bind are
		// reported as partial (fabric-lifecycle-events-v1=1 unattached handler across 18 mixins), not fatal; a player who
		// wants the old behaviour back can ask for it:
		// -Dforbric.suppressMixins=fabric-lifecycle-events-v1.mixins.json:*,fabric-lifecycle-events-v1.client.mixins.json:*
		// fabric-biome-api-v1.mixins.json was turned off here because "the biome sources keep a hook whose backing
		// field is never assigned, and opening a world then died with NullPointerException in
		// TheEndBiomeSource.fabric_modifyBiomeSet (overrides null)". Re-measured on Round 258 and no longer off: the
		// remapped mixins bind to the merged TheEndBiomeSource (constructor <init>(Holder x5), create(HolderGetter) and
		// getNoiseBiome all resolve; 10 more handlers checked for intermediary calls, none left out), a cold boot joins
		// the world and shuts down cleanly with no NullPointerException and no biome mixin warning, and the 4 partial
		// mods stay the same while the biome config is served by default. A player who wants the old behaviour back
		// can ask for it: -Dforbric.suppressMixins=fabric-biome-api-v1.mixins.json:*
		// fabric-resource-conditions-api-v1.mixins.json was turned off here because "RegistryLoaderMixin's @Inject
		// produced a handler that does not verify (VerifyError: Bad local variable type, locals[8] top), which took
		// DataPackRegistriesHooks down with it at WorldLoader.load". Re-measured on Round 259 and no longer off: the
		// remapped mixins bind to the merged RegistryDataLoader / ReloadableServerRegistries (9 more handlers checked
		// for intermediary calls, none left out), a cold boot joins the world and runs 3700+ ticks at mean 49.98ms
		// with no VerifyError, no ClassCastException, WARN 128 unchanged and ERROR only the offline-auth 401, and the
		// shutdown ledger is clean (700 handlers checked / 0 left out). Two handlers still report partial anchors as
		// INFO (RegistryLoaderMixin 3/4 missing @At(INVOKE) RegistryLoader.load in RegistryDataLoader.load;
		// ReloadableRegistriesMixin 4/5 missing @At(INVOKE_ASSIGN) getOps in ReloadableServerRegistries.reload), and
		// the config is relaxed as usual when an anchor moves. A player who wants the old behaviour back can ask for:
		// -Dforbric.suppressMixins=fabric-resource-conditions-api-v1.mixins.json:*
		DISABLED_GUEST_CONFIGS = java.util.Collections.unmodifiableMap(m);
	}

	/** The shipped policy entry for a config file name (with or without a directory), or null. */
	static String disabledGuestConfig(String configName) {
		if (configName == null) return null;
		String file = configName.replace('\\', '/');
		int slash = file.lastIndexOf('/');
		if (slash >= 0) file = file.substring(slash + 1);
		return DISABLED_GUEST_CONFIGS.get(file);
	}

	static List<String> suppressedMixinsFor(String configName) { // package-private for ForbricMixinServiceTest
		List<String> out = new ArrayList<>();

		if (MergedBaseMixinCompat.enabled()) {
			collectSuppressed(MergedBaseMixinCompat.SUPPRESSED_MIXINS, configName, out);

		}

		// Configs the line turns off whole, keyed by the config file a guest ships. Unlike the derived list these are
		// not a guess about one mixin's anchors: in each of them Mixin had already applied SOME handlers whose
		// contracts the suppressed counterparts were supposed to complete, so the first caller threw
		// "UnsupportedOperationException: Implemented via mixin" or a handler that did not verify.
		if (disabledGuestConfig(configName) != null && !out.contains("*")) out.add("*");

		String csv = System.getProperty("forbric.suppressMixins");
		if (csv != null && !csv.isEmpty()) {
			collectSuppressed(List.of(csv.split(",")), configName, out);
		}

		String keep = System.getProperty("forbric.keepMixins");
		if (keep != null && !keep.isEmpty() && !out.isEmpty()) {
			List<String> kept = new ArrayList<>();
			collectSuppressed(List.of(keep.split(",")), configName, kept);
			out.removeAll(kept);
		}

		return out.isEmpty() ? Collections.emptyList() : out;
	}

	/** The entries of a mixin config's {@code mixins}, {@code client} and {@code server} arrays. */
	private static List<String> mixinsDeclaredIn(String json) {		List<String> out = new ArrayList<>();
		java.util.regex.Matcher m = java.util.regex.Pattern
				.compile("\"(?:mixins|client|server)\"\\s*:\\s*\\[(.*?)\\]", java.util.regex.Pattern.DOTALL)
				.matcher(json);
		while (m.find()) {
			java.util.regex.Matcher token = java.util.regex.Pattern.compile("\"([A-Za-z0-9_$]+)\"").matcher(m.group(1));
			while (token.find()) {
				if (!out.contains(token.group(1))) out.add(token.group(1));
			}
		}
		return out;
	}

	/**
	 * A config entry's binary class name, from the config's own {@code package} plus the entry.
	 *
	 * <p>The entries are simple names ({@code ServerLoginNetworkHandlerMixin}); the class resource only exists under
	 * the package the config declares. Null when the config declares no package, because guessing one would read the
	 * wrong class or none.
	 */
	private static String internalNameOf(String json, String simpleName) {
		java.util.regex.Matcher pkg = java.util.regex.Pattern
				.compile("\"package\"\\s*:\\s*\"([A-Za-z0-9_$.]+)\"")
				.matcher(json);
		if (!pkg.find()) return null;
		String prefix = pkg.group(1).replace('.', '/');
		return prefix.isEmpty() ? simpleName : prefix + '/' + simpleName;
	}

	/** Which list put {@code configName:mixin} in {@link #suppressedMixinsFor}, in the words the report uses. */
	static String suppressionSource(String configName, String mixin) {
		String entry = configName + ":" + mixin;
		if (MergedBaseMixinCompat.enabled() && MergedBaseMixinCompat.SUPPRESSED_MIXINS.contains(entry)) {
			return "source protocol: " + MergedBaseMixinCompat.reason(configName,mixin);
		}
		String disabled = disabledGuestConfig(configName);
		if (disabled != null) return "1.21.1 line: " + disabled;

		return "-Dforbric.suppressMixins";
	}

	private static void collectSuppressed(List<String> entries, String configName, List<String> out) {
		for (String raw : entries) {
			String entry = raw.trim();
			if (entry.isEmpty()) continue;

			int colon = entry.indexOf(':');
			if (colon <= 0 || colon >= entry.length() - 1) continue;

			if (entry.substring(0, colon).trim().equals(configName)) {
				String mixin = entry.substring(colon + 1).trim();
				if (!out.contains(mixin)) out.add(mixin);
			}
		}
	}

	/**
	 * Every mixin config that came from a discovered GUEST mod — relaxed by default.
	 *
	 * <p>Populated by {@link KernelMixinBootstrap} from the exact config list it registers. The kernel authors no
	 * mixins of its own, so every registered config belongs to a guest mod; infrastructure names are excluded
	 * anyway so a future kernel-owned config would still fail loudly.
	 */
	private static volatile java.util.Set<String> guestConfigs = java.util.Set.of();

	/** Every registered mixin config name, relaxed or not — the input {@link ForeignMixinTargets} indexes. */
	private static volatile java.util.Set<String> registeredConfigs = java.util.Set.of();

	/** Every mixin config registered this run, in registration order. Empty before {@link #setGuestConfigs}. */
	public static java.util.Set<String> registeredConfigNames() {
		return registeredConfigs;
	}

	/**
	 * Records the guest mixin configs to relax. Called once, before any config is read.
	 *
	 * <p>Relaxing only {@code fabric-*} (the old hardcoded launch-script glob) meant a single unpatchable injector
	 * in ANY other real mod aborted the whole launch: {@code collective} ships a {@code collective_fabric.mixins.json}
	 * whose {@code PlayerMixin} descriptor no longer matches the merged base, and because the name does not start
	 * with {@code fabric-} it was a fatal {@code MixinApplyError} rather than a soft skip. Guest mixins are written
	 * against vanilla bytecode while the base is byte-merged, so ANY guest config can meet a moved anchor — the
	 * relaxation belongs to "is this a guest mod's config", not to one naming convention. (This mirrors the
	 * differential oracle, which relaxes every discovered guest mod's configs and excludes only infrastructure.)
	 */
	public static void setGuestConfigs(Collection<String> configs) {
        MergedBaseMixinCompat.reset();
		// Recorded BEFORE the relax gate, and unconditionally: this list is also what tells the guest-mixin adapter
		// which classes some OTHER mod's mixin will add members to (see ForeignMixinTargets). That question is
		// independent of whether configs are relaxed, so -Dforbric.relaxGuestMixins=off must not empty it.
		if (configs != null) {
			java.util.Set<String> all = new java.util.LinkedHashSet<>();
			for (String config : configs) {
				if (config != null && !config.isEmpty()) all.add(config);
			}
			// In registration order, as the getter promises: Set.copyOf kept none, and MixinAddedMembers needs the
			// order Mixin creates the configs in to tell which of two equal-priority mixins applies first.
			registeredConfigs = java.util.Collections.unmodifiableSet(all);
		}

		if (configs == null || "off".equalsIgnoreCase(System.getProperty("forbric.relaxGuestMixins", "on"))) {
			guestConfigs = java.util.Set.of();
			return;
		}
		java.util.Set<String> guests = new java.util.LinkedHashSet<>();
		for (String config : configs) {
			if (config == null || config.isEmpty()) continue;
			if (isInfrastructureConfig(config)) continue;
			guests.add(config);
		}
		guestConfigs = java.util.Set.copyOf(guests);
	}

	/**
	 * Kernel configs, never relaxed — a genuine failure in our own code must crash loudly.
	 *
	 * <p>This used to also exclude {@code forge.}, {@code neoforge.} and {@code minecraft.}, on the theory that they
	 * name the ecosystem runtimes' own configs. One runtime config exists: NeoForge's {@code neoforge.mixins.json}
	 * (two accessors), which {@code KernelBoot} registers from the {@code --runtimeJar} it came in, like a mod's. It
	 * is relaxed like a guest's on purpose — an accessor the merged base cannot take then breaks only the NeoForge
	 * feature that casts to it, and is reported, instead of stopping the game. And the moment Forge/NeoForge GUEST
	 * configs joined the registered set, those prefixes became a live hazard: a guest config legitimately named
	 * {@code forge.mixins.json} would silently not be relaxed, so one unpatchable injector in it becomes a fatal
	 * {@code MixinApplyError} instead of the soft skip that general relaxation exists to provide.
	 *
	 * <p>Keep {@code forbric}: the kernel authors no mixins today, but if it ever does, that one must fail loudly.
	 */
	static boolean isInfrastructureConfig(String config) {
		return config.startsWith("forbric");
	}

	/**
	 * Whether this config is relaxed: it came from a guest mod, or {@code -Dforbric.relaxMixinOverwrites} names it
	 * (trailing {@code *} = prefix glob). {@code -Dforbric.relaxGuestMixins=off} restores strict behaviour.
	 *
	 * <p>Package-private rather than private so a test can pin which names relax without booting Mixin — the
	 * distinction is invisible at runtime until exactly one injector fails, at which point it decides between a soft
	 * skip and a fatal apply error.
	 */
	/** Whether every config that declares mixin {@code binary} is one the kernel relaxes (never an unknown owner). */
	static boolean allOwnersRelaxed(String binary) {
		java.util.Set<String> owners = FinalMixinApplications.configNames(binary);
		return !owners.isEmpty() && owners.stream().allMatch(ForbricMixinService::isRelaxedConfig);
	}

	static boolean isRelaxedConfig(String name) {
		if (guestConfigs.contains(name)) return true;

		String csv = System.getProperty("forbric.relaxMixinOverwrites");
		if (csv == null || csv.isEmpty()) return false;

		for (String raw : csv.split(",")) {
			String entry = raw.trim();
			if (entry.isEmpty()) continue;

			if (entry.endsWith("*")) {
				if (name.startsWith(entry.substring(0, entry.length() - 1))) return true;
			} else if (name.equals(entry)) {
				return true;
			}
		}

		return false;
	}
}

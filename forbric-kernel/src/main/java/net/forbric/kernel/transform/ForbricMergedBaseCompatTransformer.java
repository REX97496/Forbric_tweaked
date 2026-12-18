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

package net.forbric.kernel.transform;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.api.Ecosystem;
import net.forbric.api.EventBridges;
import net.forbric.api.ForeignType;
import net.forbric.api.GameEventBridge;
import net.forbric.kernel.util.ForbricLog;

/**
 * Repairs class-local bytecode invariants that can drift when two patched Minecraft bases are merged.
 */
public final class ForbricMergedBaseCompatTransformer implements ClassTransformer {
	/**
	 * Reads another class's bytes, for the one repair that has to look up the superclass chain. Null when the
	 * transformer was built without one, in which case that repair stands down rather than guessing.
	 */
	private final java.util.function.Function<String, byte[]> classBytes;

	/** Without a resolver: every repair except the shadowing-override one, which needs to read other classes. */
	public ForbricMergedBaseCompatTransformer() {
		this(null);
	}

	public ForbricMergedBaseCompatTransformer(java.util.function.Function<String, byte[]> classBytes) {
		this.classBytes = classBytes;
	}

	@Override
	public String name() {
		return "forbric-merged-base-compat";
	}

	@Override
	public AnchorSet anchors() {
		// Independent repairs behind one `changed` flag -- dungeon generation, key mappings, the particle map,
		// default attributes, the save on teardown. Each one can stop applying on its own, and a single
		// class-level answer cannot see that. This is the largest reservoir of the failure this mechanism
		// exists for, and it needs one claim per repair rather than one anchor per class.
		//
		// COUNTED, never written down. This sentence said "47" and the comment above it said "Forty" while
		// REPAIRS held 49: two self-descriptions that drifted because nothing compared them to anything, in
		// the one class whose entire job is that a silent change gets noticed. The list is the number.
		return AnchorSet.scanned(REPAIRS.size() + " independent repairs across the whole base, each needing its own claim");
	}

	@Override
	public byte[] transform(String className, byte[] classBytes, TransformContext context) {
		return transform(className, classBytes, context, ClaimReporter.NONE);
	}

	/** The repairs {@link #transform} runs, in its order; a test pins the two lists against each other. */
	static final List<String> REPAIRS = List.of("repairLambdaBootstrapHandles", "addBlockStateModelConflictResolvers", "addBlockStateAppearanceResolver", "addMissingForgeFluidTypeBridge", "addMissingForgeKeyMappingLookupInitializer", "routeKeyMappingClickToPopulatedLookup", "giveKeyMappingItsMinecraftForgeFace", "giveKeyMappingItsVanillaMap", "giveTheVanillaParticleMapAViewOfTheLiveOne", "letDungeonsGenerateWithoutTheDataMap", "restoreDoublePrecisionToTheRandomSources", "convertRadiansWithVanillasFoldedConstant", "restoreTheRegistriesKnownSetInitialiser", "callVanillasWriteByteAgain", "saveTheHeightmapsVanillaSaves", "guardNeoForgesWorldModifierPass", "letForeignResourceConditionsThrough", "letForeignResourceConditionsThroughMinecraftForge", "letFabricResourceConditionsDecide", "translateAGuestsPrivateSkipMarker", "serveDefaultAttributesBothEcosystems", "restoreForgeClientInit", "restoreForgeGeometryReload", "nameTheReloadListenersNeoForgeRefusesToName", "dropInterfaceDefaultShadowingOverrides", "tolerateEmptyCreativeTabStacks", "routePlaceItemHookToNeoForge", "bridgeOrphanedPipRenderers", "keepForgeOutboundProtocolCurrent", "surviveTheMissingForgeModelDataManager", "dropTheWindowTitlesLoaderBrand", "keepTheSaveOffTheTeardownsFailurePath", "postNeoForgesItemTooltipEvent", "askNeoForgeWhatAnItemsAttributesAre", "readTheSpawnReasonThatIsActuallyWritten", "giveTheUnwrittenLoggerAValue", "addTheMissingCapabilityLifecycleStubs", "addTheMissingNbtBuilderFactory", "addMissingNoArgToForgeClientPlayerEvent", "pointSelfReadsAtTheFieldsTheClassActuallyDeclares", "unwrapOptionalHolderValues", "reportWhatTheAtlasActuallyGot", "reportWhatTheStitcherWasHanded", "postMinecraftForgesReloadListenerEvent", "giveMinecraftForgesReloadEventItsConditionContext", "letMinecraftForgeIngredientTypesDecode", "letMinecraftForgeFluidsChooseTheirModel", "letFabricFluidsAnswerTheMergedTesselate", "letFabricParticleFactoriesReachTheRegisterTheBaseDeclares", "letFabricPayloadTypesReachTheMergedCodec", "giveMinecraftForgesParticleLookupItsFirstVariant", "dropStubsThatBypassARealSuperclassMethod", "inlineTheSwitchMapTheMergeLost", "vetoUnjudgeableOverlayConditions", "hideTheLegacyLootModifierIndexFromTheDirectoryScan", "letModdedFeatureFlagsRegister", "dropTheKeyModifierSuffixBeforeParsingAKeyName", "letTheAtlasLowerItsMipLevelLikeVanilla", "wrapTheStreamsVanillaWraps", "returnFromANestedBootstrapBeforeItsTail", "letBothEcosystemsSetBurnTime", "letMinecraftForgeSeeSpawnerMobs", "letMinecraftForgeAddPackFinders", "routeItemComponentsThroughTheGate", "answerTheForgeVersionForgeCannotRead", "giveForgeServerEventsTheNoArgConstructorTheyAreProbedWith", "delegateAProbedEventsNoArgConstructorToItsOwnShortestOne", "runTheSplashTickOnlyWhenItExists", "answerTheLoadingOverlayWhenNoEarlyWindowExists", "serveEveryNamespaceTheMergedBaseCarries", "resolveDeferredHoldersThroughTheWritableRoot", "keyTheColourMapByWhatItStores", "makeTheGeneratedDispatcherTargetsPublic", "mirrorTheDefaultedRegistriesTheMergeWidened", "aliasTheVanillaLambdaTheGuestCallsByItsOfficialName", "answerTheStreamCodecCastTheGuestCalls", "readTheStageIdTheGuestRebuiltAsTheIdItAlreadyIs", "acceptBothClientExtensionsInItemInitClient");

	private static final String NEO_EVENT_HOOKS_BINARY = "net.neoforged.neoforge.event.EventHooks";

	/**
	 * One claim per repair, in {@link #REPAIRS} order. A repair with one fixed target declares it REQUIRED with
	 * the cost of its silence; one that scans by shape declares {@link AnchorSet#scanned}. Client-only targets
	 * are simply never loaded on a dedicated server, which the ledger reports as absent, not missed. The two
	 * repairs behind {@code -Dforbric.forgeClientInit} stand down with it, so switching them off is not a Miss.
	 */
	@Override
	public List<Claim> claims() {
		boolean clientInit = !"off".equalsIgnoreCase(System.getProperty("forbric.forgeClientInit", "on"));
		List<Claim> out = new ArrayList<>();
		out.add(scanned("repairLambdaBootstrapHandles", "any class whose invokedynamic still names the old loader's hook owners"));
		out.add(fixed("addBlockStateModelConflictResolvers", "net/minecraft/client/renderer/block/dispatch/BlockStateModel",
				"every block model's geometry key and conflict resolver are gone — the merged BlockStateModel lacks the methods both families call"));
		out.add(scanned("addBlockStateAppearanceResolver",
				"net.minecraft.world.level.block.Block and ...block.state.BlockState, which each inherit "
						+ "getAppearance as a default from BOTH NeoForge and fabric-api and declare neither, so the "
						+ "first mod to ask a neighbour what it looks like — any connected-texture mod — dies on "
						+ "IncompatibleClassChangeError mid-frame"));
		out.add(scanned("addMissingForgeFluidTypeBridge", "every concrete fluid under net.minecraft.world.level.material implementing NeoForge's IFluidExtension"));
		out.add(fixed("addMissingForgeKeyMappingLookupInitializer", KEY_MAPPING,
				"MinecraftForge's KeyMapping.MAP is never initialised — every traditional-Forge key registration NPEs"));
		out.add(fixed("routeKeyMappingClickToPopulatedLookup", KEY_MAPPING,
				"key presses are looked up in the lookup registration never populated — MinecraftForge mods' keys never fire"));
		out.add(fixed("giveKeyMappingItsMinecraftForgeFace", KEY_MAPPING,
				"KeyMapping lacks the MinecraftForge-typed accessors — a Forge mod setting a conflict context NoSuchMethodErrors"));
		out.add(fixed("giveKeyMappingItsVanillaMap", KEY_MAPPING,
				"KeyMapping has no vanilla-typed MAP — a mod reading it as a Map dies on NoSuchFieldError (LiquidBounce, on a key press)"));
		out.add(fixed("giveTheVanillaParticleMapAViewOfTheLiveOne", PARTICLE_RESOURCES,
				"the vanilla-typed particle provider map stays empty — particles registered the vanilla way never render"));
		out.add(fixed("letDungeonsGenerateWithoutTheDataMap", MONSTER_ROOM_FEATURE,
				"monster rooms never generate — the NeoForge data map they ask has no vanilla fallback"));
		out.add(randomSourcePrecisionEnabled()
				? new Claim(claimId("restoreDoublePrecisionToTheRandomSources"), AnchorSet.of(
						new AnchorSet.Anchor(XOROSHIRO_RANDOM_SOURCE.replace('/', '.'), AnchorSet.Severity.HEDGE,
								"if this base ever assembles nextDouble() out of floats, every noise octave's origin moves "
										+ "with it; measured on 1.21.1 it already multiplies 53 random bits by 1.1102230246251565E-16"),
						new AnchorSet.Anchor(BIT_RANDOM_SOURCE.replace('/', '.'), AnchorSet.Severity.HEDGE,
								"if this base ever assembles nextDouble() out of floats, it can return exactly 1.0; measured "
										+ "on 1.21.1 it builds a 53-bit long from two ints and scales by 1.1102230246251565E-16")))
				: scanned("restoreDoublePrecisionToTheRandomSources", "-D" + RANDOM_PRECISION_PROPERTY + "=off"));
		out.add(fixed("convertRadiansWithVanillasFoldedConstant", "net/minecraft/world/entity/Entity",
				"every angle the game computes from a vector is off in the eighth digit — the merged base divides by "
						+ "pi at run time where vanilla multiplies by a constant it folded in float"));
		// AFTER the radians claim, because TransformerAnchorCensusTest compares REPAIRS against the claims in
		// TRANSFORM ORDER -- the first attempt at this repair appended to REPAIRS but inserted the claim BEFORE
		// this block, so the two lists disagreed and the census named it.
		// scanned(), not fixed(): this repair by construction does NOT land on the default line -- 26.2's
		// MappedRegistry.<clinit> already assigns KNOWN, so the method returns false there on purpose. fixed()
		// means "this claim must land on the staged base", and claiming that would be a lie the ledger test
		// correctly refuses. scanned() means "declared, and known not to land here".
		out.add(scanned("restoreTheRegistriesKnownSetInitialiser",
				"the merge dropped MappedRegistry.KNOWN's initialiser on a line whose <clinit> lacks it; the "
						+ "default line assigns it already, so the repair stands down there by design"));
		out.add(vanillaWriteByteEnabled()
				? fixed("callVanillasWriteByteAgain", PLAYER_ABILITIES_PACKET,
						"a packet writes its byte through NeoForge's writeByte(byte), so a mixin on vanilla's writeByte(int) "
								+ "there binds nothing — ViaFabricPlus' old-protocol ability flags, a required injector")
				: scanned("callVanillasWriteByteAgain", "-D" + VANILLA_WRITE_BYTE_PROPERTY + "=off"));
		out.add(savedHeightmapsEnabled()
				? fixed("saveTheHeightmapsVanillaSaves", CHUNK_STATUS,
						"an unfinished chunk is saved with the two worldgen heightmaps vanilla never persists, and "
								+ "reloads with them stale — a feature placed on WORLD_SURFACE_WG then lands somewhere "
								+ "vanilla would not put it")
				: scanned("saveTheHeightmapsVanillaSaves", "-D" + SAVED_HEIGHTMAPS_PROPERTY + "=off"));
		out.add(fixed("guardNeoForgesWorldModifierPass", NEO_SERVER_LIFECYCLE_HOOKS,
				"NeoForge's biome/structure modifier pass is neutered — every neoforge:biome_modifier does nothing"));
		out.add(fixed("letForeignResourceConditionsThrough", ICONDITION,
				"another ecosystem's condition type fails NeoForge's evaluator and the whole registry load with it"));
		out.add(fixed("letForeignResourceConditionsThroughMinecraftForge", FORGE_ICONDITION,
				"another ecosystem's condition type fails MinecraftForge's evaluator and the whole registry load with it"));
		out.add(fixed("letFabricResourceConditionsDecide", CONDITIONAL_OPS,
				"fabric:load_conditions has no evaluator — a Fabric mod's conditional data files all load"));
		// Scanned, not fixed: on 1.21.1 the reader this names has no DataResult at all. javap -c of
		// SimpleJsonResourceReloadListener.scanDirectory(ResourceManager, String, Gson, Map) shows exactly one
		// Map.put (offset 100) fed straight from GsonHelper.fromJson, and the class contains zero calls to
		// DataResult.ifSuccess — this line's scanDirectory is the plain vanilla one, so there is no cast for a
		// guest's skip marker to reach. The reader that does carry the condition layer (ConditionalOps) is the
		// registry loader, and that seam is served by letFabricResourceConditionsDecide.
		out.add(scanned("translateAGuestsPrivateSkipMarker",
				"1.21.1's SimpleJsonResourceReloadListener.scanDirectory has no DataResult.ifSuccess call to translate — "
						+ "its body parses and Map.puts, so a guest skip marker cannot reach a cast here"));
		out.add(fixed("serveDefaultAttributesBothEcosystems", DEFAULT_ATTRIBUTES,
				"DefaultAttributes reads only the ecosystem that won the merge — the other's entities \"have no attributes\""));
		out.add(clientInit ? fixed("restoreForgeClientInit", "net/minecraft/client/Minecraft",
				"ForgeHooksClient.initClientHooks never runs — traditional-Forge key mappings, renderers and layers are never registered")
				: scanned("restoreForgeClientInit", "switched off by -Dforbric.forgeClientInit=off"));
		out.add(clientInit ? fixed("restoreForgeGeometryReload", "net/minecraft/client/resources/model/ModelManager",
				"MinecraftForge's geometry loaders never reload — Forge OBJ/custom models are missing")
				: scanned("restoreForgeGeometryReload", "switched off by -Dforbric.forgeClientInit=off"));
		out.add(fixed("nameTheReloadListenersNeoForgeRefusesToName", ADD_CLIENT_RELOAD_LISTENERS,
				"a Fabric mod's client reload listener kills the client — NeoForge refuses to name it"));
		out.add(scanned("dropInterfaceDefaultShadowingOverrides", "native-absent delegates with one proved current interface default"));
		out.add(fixed("tolerateEmptyCreativeTabStacks", NEO_EVENT_HOOKS_BINARY.replace('.', '/'),
				"one empty stack from any mod aborts the whole creative menu"));
		out.add(fixed("routePlaceItemHookToNeoForge", ITEM_STACK,
				"placing any block ClassCastExceptions on the server thread — ItemStack.useOn drains a NeoForge-typed snapshot list as MinecraftForge's"));
		out.add(fixed("bridgeOrphanedPipRenderers", GUI_RENDERER,
				"a picture-in-picture renderer registered the vanilla way never draws"));
		out.add(fixed("keepForgeOutboundProtocolCurrent", "net/minecraft/network/Connection",
				"MinecraftForge's channels pick their packet type from a protocol field nothing writes — Forge networking sends the wrong packet type"));
		out.add(fixed("surviveTheMissingForgeModelDataManager", "net/minecraft/client/renderer/extract/LevelExtractor",
				"the block-breaking overlay crashes the render frame on MinecraftForge's absent model-data manager"));
		out.add(fixed("dropTheWindowTitlesLoaderBrand", "net/minecraft/client/Minecraft",
				"the window title carries another loader's brand"));
		// Scanned, not fixed: this line has no teardownPublishedState and no hazard to guard. javap of
		// IntegratedServer.stopServer() on 1.21.1 is `aload_0; invokespecial MinecraftServer.stopServer()V;
		// return` — nothing throws before a save, because nothing else runs. The save itself is vanilla's:
		// MinecraftServer.stopServer saves players (PlayerList.saveAll) and the level before it tears anything
		// down. The 26.x teardown that could throw does not exist here.
		out.add(scanned("keepTheSaveOffTheTeardownsFailurePath",
				"1.21.1's IntegratedServer.stopServer is a bare super call and has no teardownPublishedState to wrap — "
						+ "the save-loss ordering this guards is 26.x shape"));
		// Deliberately scanned, not fixed: this repair needs a TooltipDisplay local to hand the six-argument
		// NeoForge event, and 1.21.1 has no such type at all (javap: ItemTooltipEvent here is
		// (ItemStack, Player, List, TooltipFlag, Item$TooltipContext), five parameters). The feature is NOT
		// missing on that base — ItemTooltipBridgeInjector carries it instead, reading the four operand locals off
		// the Forge call site and letting KernelItemTooltip pick the five- or six-parameter shape at runtime. Two
		// repairs posting the same event would deliver every NeoForge tooltip line twice, so declining here is the
		// correct behaviour on a five-parameter base rather than a loss to report.
		out.add(scanned("postNeoForgesItemTooltipEvent",
				"bases whose ItemTooltipEvent has a TooltipDisplay: this repair posts it from inside the merged-base "
						+ "pass. Bases without that type (1.21.1) are served by ItemTooltipBridgeInjector, which posts the "
						+ "five-parameter shape instead — posting both would double every tooltip line"));
		out.add(fixed("askNeoForgeWhatAnItemsAttributesAre", ITEM_STACK,
				"an item's attributes are read off the raw component — elytra flight and every NeoForge attribute modifier stop working"));
		out.add(new Claim(claimId("readTheSpawnReasonThatIsActuallyWritten"), AnchorSet.of(
				new AnchorSet.Anchor("net.minecraft.world.entity.Mob", AnchorSet.Severity.HEDGE,
						"if a base ever declares getSpawnReason() next to a field nothing writes, spawn-reason logic would "
								+ "read null; 1.21.1 declares getSpawnType() over spawnType and no getSpawnReason() at all"))));
		out.add(scanned("giveTheUnwrittenLoggerAValue", "any class with a static final Logger the merge left unassigned"));
		// The capability composition (E) runs first in the same phase and composes the three roots itself on every
		// launch — -Dforbric.forgeCapabilities=off turns off its dispatch, not the composition the roots' merged
		// definition requires — so the stubs are its fallback and are expected to find nothing. Measured on gate-m9:
		// all three declined, exactly because the composed methods were already there.
		out.add(scanned("addTheMissingCapabilityLifecycleStubs", "the capability composition composes the roots first; these stubs are its fallback"));
		out.add(fixed("addTheMissingNbtBuilderFactory", "net/minecraft/nbt/CompoundTag",
				"CompoundTag.builder() is gone — IForgeBlockPos.toCompoundTag and ForgeHooks.createEmptyStructure NoSuchMethodError"));
		out.add(fixed("addMissingNoArgToForgeClientPlayerEvent", FORGE_CLIENT_PLAYER_LOGGING_IN,
				"connecting to a server dies on NoSuchMethodException while Forge's bus enumerates this event's "
						+ "listeners — ForgeMod never constructs, so every forge:* registry is missing"));
		out.add(scanned("pointSelfReadsAtTheFieldsTheClassActuallyDeclares",
				"the Fabric-native twin this repairs is a 1.21.1-only merge artefact — 26.2 ships no "
						+ "CustomPacketPayload$1$forbricneo at all, so finding nothing here is the expected outcome"));
		out.add(scanned("unwrapOptionalHolderValues",
				"a Holder that carries an Optional the merge wrapped around the value — only the 1.21.1 "
						+ "splice produces one, and unwrapping it is the identity everywhere else"));
		out.add(scanned("reportWhatTheAtlasActuallyGot", "every atlas that parses a source list — the probe edits the two methods that decide what an atlas is stitched from, and both exist in either line"));
		out.add(scanned("reportWhatTheStitcherWasHanded", "one stitch per atlas name — the SpriteLoader class and its stitch(List,int,Executor) method exist in either line, and reporting what it was handed cannot change what it stitches"));
		// Scanned, not fixed: measured on 1.21.1, ReloadableServerResources already calls BOTH
		// EventHooks.onResourceReload(ReloadableServerResources, RegistryAccess) and
		// ForgeEventFactory.onResourceReload(resources, HolderLookup$Provider, RegistryAccess) itself, so there is
		// nothing to redirect and redirecting anyway would post MinecraftForge's event twice.
		out.add(scanned("postMinecraftForgesReloadListenerEvent", "a base that posts NeoForge's reload event but not "
				+ "MinecraftForge's; 1.21.1 posts both from ReloadableServerResources itself"));
		out.add(fixed("giveMinecraftForgesReloadEventItsConditionContext", FORGE_RELOAD_EVENT,
				"AddReloadListenerEvent must expose the active reload context through the Forge interface"));
		out.add(fixed("letMinecraftForgeIngredientTypesDecode", "net/minecraft/world/item/crafting/Ingredient",
				"MinecraftForge ingredient types (forge:intersection, …) fail to parse — every recipe using one is dropped"));
		out.add(fixed("letMinecraftForgeFluidsChooseTheirModel", FLUID_RENDERER,
				"a MinecraftForge fluid renders with vanilla water's model and tint"));
		// scanned(), not fixed(): the class this repairs is 1.21.1's LiquidBlockRenderer, and 26.2 ships no such
		// class at all — an anchor there could never be handed its target, which the census treats as a defect
		// rather than as "this line has nothing to repair". Same shape, and the same reasoning, as
		// pointSelfReadsAtTheFieldsTheClassActuallyDeclares above.
		out.add(scanned("letFabricFluidsAnswerTheMergedTesselate",
				"net/minecraft/client/renderer/block/LiquidBlockRenderer is the 1.21.1 fluid renderer; on 26.2 the same "
						+ "seam is FluidRenderer, which letMinecraftForgeFluidsChooseTheirModel already widens, so "
						+ "finding nothing to repair here is the expected outcome"));
		// scanned, not fixed: the class being repaired belongs to fabric-particles-v1, a guest jar that neither
		// staged base carries, so an anchor here could never be handed its target.
		out.add(scanned("letFabricParticleFactoriesReachTheRegisterTheBaseDeclares",
				"fabric-particles-v1's own registry class is a guest jar's, not the base's; there is nothing of it in "
						+ "either staged base to hand this anchor, which is the expected outcome"));
		// Scanned, not fixed: the class it edits is a base class, but the seam it edits is NeoForge's four-argument
		// codec overload, which is this line's shape. On 26.2 the same packets build their codec another way and
		// the repair correctly finds nothing to hand over, so a REQUIRED anchor would report that as broken.
		out.add(scanned("letFabricPayloadTypesReachTheMergedCodec",
				"the four-argument CustomPacketPayload.codec is NeoForge's 1.21.1 shape; a line whose packets build "
						+ "their codec another way has nothing for this repair to hand fabric's registry, and that is "
						+ "the expected outcome"));
		out.add(fixed("giveMinecraftForgesParticleLookupItsFirstVariant", WEIGHTED_VARIANTS,
				"WeightedVariants.first is never written — MinecraftForge's particle lookup reads null"));
		out.add(scanned("dropStubsThatBypassARealSuperclassMethod", "native-absent delegates with a proved public current superclass implementation"));
		out.add(scanned("inlineTheSwitchMapTheMergeLost", "absent compiler map fields whose actual native initialization proves each enum case"));
		// Scanned, not fixed: 1.21.1's OverlayEntry is a record of exactly (InclusiveRange<Integer> format,
		// String overlay) — javap shows those two components and no condition component in either staged base. The
		// codec therefore drops a condition key before the record exists, and isApplicable(int) has nothing to
		// consult. Vetoing here would need the CODEC wrapped, not this record patched.
		out.add(scanned("vetoUnjudgeableOverlayConditions",
				"1.21.1's OverlayMetadataSection$OverlayEntry has no condition component to judge — its record is "
						+ "(format, overlay), so a condition key never reaches a decision point"));
		out.add(new Claim(claimId("hideTheLegacyLootModifierIndexFromTheDirectoryScan"), AnchorSet.of(
				new AnchorSet.Anchor(LOOT_MODIFIER_MANAGER_NEO.replace('/', '.'), AnchorSet.Severity.REQUIRED,
						"NeoForge's loot-modifier manager parse-fails MinecraftForge's legacy index file on every reload"),
				new AnchorSet.Anchor(LOOT_MODIFIER_MANAGER_FORGE.replace('/', '.'), AnchorSet.Severity.REQUIRED,
						"MinecraftForge's loot-modifier manager parse-fails its own index as a modifier on every reload"))));
		out.add(fixed("letModdedFeatureFlagsRegister", FEATURE_FLAGS,
				"NeoForge mods' declared feature flags are never registered — a mod asking for its own flag dies in its static "
						+ "initialiser and its datapack then fails the whole registry load"));
		// Both of these are switched off by their own property, and a claim that stays REQUIRED while its repair is
		// off reports the switch as a broken anchor. The lesson is J11's: a conditional repair declares a
		// conditional claim, or the census stops meaning what it says.
		out.add(keyModifierSuffixEnabled()
				? fixed("dropTheKeyModifierSuffixBeforeParsingAKeyName", INPUT_CONSTANTS,
						"one modded key bound with a modifier throws out of options.txt parsing — the player loses EVERY setting")
				: scanned("dropTheKeyModifierSuffixBeforeParsingAKeyName", "-D" + KEY_SUFFIX_PROPERTY + "=off"));
		// The repair itself is structural and runs wherever its proof holds; the anchor is only the ledger's
		// account of the one platform class that MUST be bounded. Without it a proof that rejects the real
		// SpriteLoader is exactly the old failure: a permanent black screen, and nothing in the log saying why.
		// Scanned, not required: measured on every 1.21.1 launch, all fourteen atlases upload at their real size
		// (blocks 1024x512x4 from 1698 sprites, armor_trims 1024x1024x4, gui 1024x512x0) and the log carries no
		// "Unable to fit", no "limits mip level" and no "dropping miplevel" line at all — SpriteLoader's mip path
		// never lowers anything here, so the black-screen hazard this guards has no shape to fire on.
		out.add(mipmapLoweringEnabled()
				? scanned("letTheAtlasLowerItsMipLevelLikeVanilla",
						"every atlas on this base uploads at its full stitched size and SpriteLoader never lowers a mip "
								+ "level, so there is no failing upload to repair")
				: scanned("letTheAtlasLowerItsMipLevelLikeVanilla", "-D" + MIPMAP_PROPERTY + "=off"));
		out.add(fixed("wrapTheStreamsVanillaWraps", BOOTSTRAP,
				"System.out and System.err are never routed into log4j, so every line a mod PRINTS rather than logs "
						+ "is absent from latest.log — including the debug output a mod is told to turn on when it "
						+ "misbehaves"));
		out.add(fixed("returnFromANestedBootstrapBeforeItsTail", BOOTSTRAP,
				"MinecraftForge's ForgeRegistries re-enters Bootstrap.bootStrap() from inside the first one, so every "
						+ "mixin at its TAIL runs twice, the first time half-way through bootstrap — a Fabric mod that "
						+ "initialises there once (cristellib) throws and the server does not start"));
		out.add(fixed("letBothEcosystemsSetBurnTime", FUEL_VALUES,
				"NeoForge's FurnaceFuelBurnTimeEvent is never posted, so a NeoForge mod cannot change how long "
						+ "anything burns while a MinecraftForge one can"));
		out.add(fixed("letMinecraftForgeSeeSpawnerMobs", BASE_SPAWNER,
				"MobSpawnEvent$FinalizeSpawn is never posted, so a MinecraftForge mod can neither see nor refuse "
						+ "a mob a spawner produces"));
		out.add(scanned("letMinecraftForgeAddPackFinders",
				"AddPackFindersEvent is never posted, so a MinecraftForge mod's own data pack is never offered "
						+ "to any repository"));
		// scanned(), and LAST, so the REPAIRS list and this list agree in transform order --
		// TransformerAnchorCensusTest compares them element by element.
		// scanned() because the retarget only lands where ForgeHooks still calls ForgeEventFactory directly;
		// that is what stops Foods ending the 1.21.1 boot, and "must land on the staged base" would be false.
		out.add(scanned("routeItemComponentsThroughTheGate",
				"Foods cannot initialise: its stew bowls build an ItemStack, Item.components reaches "
						+ "ForgeEventFactory, and FML is not up yet"));
		// scanned(), LAST, so REPAIRS / claims / execution agree in order. scanned because the merged base
		// genuinely has no Implementation-Version, so on a base WITH one this repair would land differently.
		out.add(scanned("answerTheForgeVersionForgeCannotRead",
				"ForgeVersion.<clinit> cannot read a version out of the merged base manifest, so it declares "
						+ "the environment invalid and the boot ends"));
		// scanned(), LAST. Self-gating rather than line-gated: it fires on a class whose superclass is
		// ServerLifecycleEvent, which is true on 1.21.1 and false on 26.2 (there ServerStartingEvent is a
		// Record implementing the interface), so the line where the probe does not exist is untouched by
		// construction rather than by a flag.
		out.add(scanned("giveForgeServerEventsTheNoArgConstructorTheyAreProbedWith",
				"Forge's EventListenerHelper instantiates a CONCRETE event class through a no-arg constructor to "
						+ "obtain its ListenerList, and nothing in the ServerLifecycleEvent chain has one"));
		// scanned(), LAST. A SECOND, MORE GENERAL strategy than the one above, because that one decides from the
		// immediate superclass and this family is one indirection deeper: Event <- ModLifecycleEvent <-
		// FMLCommonSetupEvent, where the immediate superclass is neither a bus base nor ServerLifecycleEvent.
		// This one needs no knowledge of any other class: it delegates to the event's OWN shortest constructor
		// with null/zero arguments, so it cannot depend on visit order and cannot chain to a super() that does
		// not exist. The instance is discarded by the probe.
		out.add(scanned("delegateAProbedEventsNoArgConstructorToItsOwnShortestOne",
				"FML lifecycle events are probed for a no-arg constructor too, and their chain is "
						+ "Event <- ModLifecycleEvent <- the event, one level deeper than the first strategy reaches"));
		// scanned(), LAST. Narrower than emptying BackgroundWaiter.runAndTick, which would also drop the
		// ExecutorService.submit that carries the bootstrap TASK itself.
		out.add(scanned("runTheSplashTickOnlyWhenItExists",
				"NeoForge's bootstrap loop calls a tick Runnable that is null when no early loading window is "
						+ "running, which is every kernel launch, so the client dies in Bootstrap at Main.main:114"));
		// scanned(), LAST. The same retarget recipe as the row above, one frame further into the client boot.
		out.add(scanned("answerTheLoadingOverlayWhenNoEarlyWindowExists",
				"DisplayWindow.loadingOverlay answers with a sentinel (\"How did you get here?\"), so the overlay "
						+ "handoff from Minecraft.<init> dies on a line this subsystem supports elsewhere"));
		out.add(scanned("serveEveryNamespaceTheMergedBaseCarries",
				"VanillaPackResources.getNamespaces returns a set naming only vanilla, so NeoForge's own shader "
						+ "lookup cannot resolve assets/neoforge even though the merged base carries it"));
		// scanned(), LAST. One GETSTATIC becomes an INVOKESTATIC: same stack, same instruction count, no frames.
		out.add(scanned("resolveDeferredHoldersThroughTheWritableRoot",
				"NeoForge's DeferredHolder resolves its registry through BuiltInRegistries.REGISTRY, which is "
						+ "Forge-wrapped on this base while the registration window writes to the plain "
						+ "WRITABLE_REGISTRY behind it, so a registered entry is not found by its key"));
		out.add(scanned("keyTheColourMapByWhatItStores",
				"BlockColors and ItemColors file each handler under the Block or ItemLike register was handed, "
						+ "while the merged getColor asks ForgeRegistries.getDelegateOrThrow for a Holder.Reference "
						+ "— two different keys, so every lookup misses and every tinted sprite draws its raw "
						+ "greyscale texture instead of its colour"));
		out.add(scanned("makeTheGeneratedDispatcherTargetsPublic",
				"the eventbus compiles a handler class in its own loader for every registered lambda, and Forge keeps its "
						+ "dispatch targets package-private — a different loader is a different runtime package, so the very first step of "
						+ "the delivery dies on IllegalAccessError before the listener body runs"));
		// scanned(). Two instructions appended per widened registry, no branch introduced, so no StackMapTable.
		out.add(fixed("mirrorTheDefaultedRegistriesTheMergeWidened", "net.minecraft.core.registries.BuiltInRegistries",
				"fabric-api's transfer module asks for BuiltInRegistries.LOOT_NUMBER_PROVIDER_TYPE at the type it is stored as, and the merge widened the declaration — NoSuchFieldError in ItemVariant.<clinit> during Bootstrap"));
		// scanned(), not fixed(): one hop to a method the class already declares, no branch, no StackMapTable — but
		// 26.x names this class Identifier, so a fixed() anchor would be absent by design there and the census reads
		// an absent target as a repair whose class this line never had. The repair logs its own line where it applies.
		out.add(scanned("aliasTheVanillaLambdaTheGuestCallsByItsOfficialName",
				"fabric-api-base calls lambda$read$0(String, String), the shape that base's read() had, and on this line"
						+ " the only lambda$read$0 takes (String, ResourceLocationException) — NoSuchMethodError in"
						+ " Event.<clinit> during Bootstrap. Lines that call the class Identifier have nothing to alias."));
		// scanned() for the same reason as the resource-location alias above: one hop to a method this interface
		// already declares, and the census should not treat a line that keeps the name from failing on it.
		out.add(scanned("answerTheStreamCodecCastTheGuestCalls",
				"fabric-transfer-api-v1 builds its item packet codec with StreamCodec.cast(codec, getter, codec,"
						+ " getter, constructor), the name that method has on newer bases; on this line the same shape is"
						+ " called composite, so the call died with NoSuchMethodError during Bootstrap"));
		// scanned(): the call site only exists once fabric-rendering-v1's ShaderProgramMixin has modified the local,
		// and a base run without that guest keeps vanilla's own path through the same instruction. A fixed() anchor
		// would then report the repair absent on a base that has nothing to repair.
		out.add(scanned("readTheStageIdTheGuestRebuiltAsTheIdItAlreadyIs",
				"ShaderInstance.getOrCreate, where fabric-rendering-v1's modifyStageId hands back a full id because it"
						+ " was written against Yarn's one-argument Identifier.of, and this base's two-argument"
						+ " fromNamespaceAndPath prefixes the namespace a second time — the shader then has an invalid"
						+ " ResourceLocation and the first resource reload never finishes"));

		// fixed(), LAST. Both staged merged bases (1.21.1 and 26.2) carry the same merged Item shape: the
		// MinecraftForge constructor hook initClient() builds a Consumer<MinecraftForge IClientItemExtensions>
		// and hands it to initializeClient(Consumer), which NeoForge mods implement against NEOFORGE's
		// IClientItemExtensions — the first NeoForge item whose initializeClient calls accept() dies with
		// ClassCastException during construction (Create's SimpleCustomRenderer), aborting the whole mod.
		out.add(fixed("acceptBothClientExtensionsInItemInitClient", "net/minecraft/world/item/Item",
				"Item.<init> calls the MinecraftForge initClient, whose Consumer casts whatever a mod passes "
						+ "to MinecraftForge's IClientItemExtensions while NeoForge mods (Create, Create Crafts & "
						+ "Additions) pass NeoForge's — ClassCastException while registering create:cardboard_sword"));

		return List.copyOf(out);
	}

	private Claim fixed(String repair, String internalTarget, String cost) {
		return new Claim(claimId(repair), AnchorSet.of(new AnchorSet.Anchor(internalTarget.replace('/', '.'), AnchorSet.Severity.REQUIRED, cost)));
	}

	private Claim scanned(String repair, String why) {
		return new Claim(claimId(repair), AnchorSet.scanned(why));
	}


	/** Reports {@code id} as applied when {@code applied}; the repair's own answer is returned unchanged. */
	private boolean claim(ClaimReporter reporter, String id, boolean applied) {
		if (applied) reporter.hit(claimId(id));
		return applied;
	}
	private boolean claim(ClaimReporter reporter, String id, boolean changed, boolean satisfied) {
		if (changed || satisfied) reporter.hit(claimId(id));
		return changed;
	}

	private String claimId(String repair) {
		return name() + "#" + repair;
	}

	@Override
	public byte[] transform(String className, byte[] classBytes, TransformContext context, ClaimReporter reporter) {
		if (classBytes == null || classBytes.length == 0) return classBytes;
		try {
			boolean namedOldLoader = stillNamesTheOldLoader(classBytes);
			ClassNode node = new ClassNode();
			new ClassReader(classBytes).accept(node, 0);
			boolean changed = net.forbric.kernel.remap.AccessWideners.widen(node);
			changed |= claim(reporter, "repairLambdaBootstrapHandles", repairLambdaBootstrapHandles(node));
			changed |= claim(reporter, "addBlockStateModelConflictResolvers", addBlockStateModelConflictResolvers(node));
			changed |= claim(reporter, "addBlockStateAppearanceResolver", addBlockStateAppearanceResolver(node));
			changed |= claim(reporter, "addMissingForgeFluidTypeBridge", addMissingForgeFluidTypeBridge(node));
			changed |= claim(reporter, "addMissingForgeKeyMappingLookupInitializer", addMissingForgeKeyMappingLookupInitializer(node));
			changed |= claim(reporter, "routeKeyMappingClickToPopulatedLookup", routeKeyMappingClickToPopulatedLookup(node));
			changed |= claim(reporter, "giveKeyMappingItsMinecraftForgeFace", giveKeyMappingItsMinecraftForgeFace(node));
			changed |= claim(reporter, "giveKeyMappingItsVanillaMap", giveKeyMappingItsVanillaMap(node));
			changed |= claim(reporter, "giveTheVanillaParticleMapAViewOfTheLiveOne", giveTheVanillaParticleMapAViewOfTheLiveOne(node));
			changed |= claim(reporter, "letDungeonsGenerateWithoutTheDataMap", letDungeonsGenerateWithoutTheDataMap(node));
			changed |= claim(reporter, "restoreDoublePrecisionToTheRandomSources", restoreDoublePrecisionToTheRandomSources(node));
			changed |= claim(reporter, "convertRadiansWithVanillasFoldedConstant", convertRadiansWithVanillasFoldedConstant(node));
			changed |= claim(reporter, "restoreTheRegistriesKnownSetInitialiser", restoreTheRegistriesKnownSetInitialiser(node));
			changed |= claim(reporter, "callVanillasWriteByteAgain", callVanillasWriteByteAgain(node));
			changed |= claim(reporter, "saveTheHeightmapsVanillaSaves", saveTheHeightmapsVanillaSaves(node));
			changed |= claim(reporter, "guardNeoForgesWorldModifierPass", guardNeoForgesWorldModifierPass(node));
			changed |= claim(reporter, "letForeignResourceConditionsThrough", letForeignResourceConditionsThrough(node));
			changed |= claim(reporter, "letForeignResourceConditionsThroughMinecraftForge", letForeignResourceConditionsThroughMinecraftForge(node));
			changed |= claim(reporter, "letFabricResourceConditionsDecide", letFabricResourceConditionsDecide(node));
			changed |= claim(reporter, "translateAGuestsPrivateSkipMarker", translateAGuestsPrivateSkipMarker(node));
			changed |= claim(reporter, "serveDefaultAttributesBothEcosystems", serveDefaultAttributesBothEcosystems(node));
			changed |= claim(reporter, "restoreForgeClientInit", restoreForgeClientInit(node));
			changed |= claim(reporter, "restoreForgeGeometryReload", restoreForgeGeometryReload(node));
			changed |= claim(reporter, "nameTheReloadListenersNeoForgeRefusesToName", nameTheReloadListenersNeoForgeRefusesToName(node));
			changed |= claim(reporter, "dropInterfaceDefaultShadowingOverrides", dropInterfaceDefaultShadowingOverrides(node));
			changed |= claim(reporter, "tolerateEmptyCreativeTabStacks", tolerateEmptyCreativeTabStacks(node));
			changed |= claim(reporter, "routePlaceItemHookToNeoForge", routePlaceItemHookToNeoForge(node));
			changed |= claim(reporter, "bridgeOrphanedPipRenderers", bridgeOrphanedPipRenderers(node));
			changed |= claim(reporter, "keepForgeOutboundProtocolCurrent", keepForgeOutboundProtocolCurrent(node));
			changed |= claim(reporter, "surviveTheMissingForgeModelDataManager", surviveTheMissingForgeModelDataManager(node));
			changed |= claim(reporter, "dropTheWindowTitlesLoaderBrand", dropTheWindowTitlesLoaderBrand(node));
			changed |= claim(reporter, "keepTheSaveOffTheTeardownsFailurePath", keepTheSaveOffTheTeardownsFailurePath(node));
			changed |= claim(reporter, "postNeoForgesItemTooltipEvent", postNeoForgesItemTooltipEvent(node));
			changed |= claim(reporter, "askNeoForgeWhatAnItemsAttributesAre", askNeoForgeWhatAnItemsAttributesAre(node), attributesAlreadyComputed(node));
			changed |= claim(reporter, "readTheSpawnReasonThatIsActuallyWritten", readTheSpawnReasonThatIsActuallyWritten(node));
			changed |= claim(reporter, "giveTheUnwrittenLoggerAValue", giveTheUnwrittenLoggerAValue(node));
			changed |= claim(reporter, "addTheMissingCapabilityLifecycleStubs", addTheMissingCapabilityLifecycleStubs(node));
			changed |= claim(reporter, "addTheMissingNbtBuilderFactory", addTheMissingNbtBuilderFactory(node));
			changed |= claim(reporter, "addMissingNoArgToForgeClientPlayerEvent",
					addMissingNoArgToForgeClientPlayerEvent(node));
			changed |= claim(reporter, "pointSelfReadsAtTheFieldsTheClassActuallyDeclares", pointSelfReadsAtTheFieldsTheClassActuallyDeclares(node));
			changed |= claim(reporter, "unwrapOptionalHolderValues", unwrapOptionalHolderValues(node));
		changed |= claim(reporter, "reportWhatTheAtlasActuallyGot", reportWhatTheAtlasActuallyGot(node));
		changed |= claim(reporter, "reportWhatTheStitcherWasHanded", reportWhatTheStitcherWasHanded(node));
			changed |= claim(reporter, "postMinecraftForgesReloadListenerEvent", postMinecraftForgesReloadListenerEvent(node));
			changed |= claim(reporter, "giveMinecraftForgesReloadEventItsConditionContext", giveMinecraftForgesReloadEventItsConditionContext(node));
			changed |= claim(reporter, "letMinecraftForgeIngredientTypesDecode", letMinecraftForgeIngredientTypesDecode(node));
			changed |= claim(reporter, "letMinecraftForgeFluidsChooseTheirModel", letMinecraftForgeFluidsChooseTheirModel(node));
		changed |= claim(reporter, "letFabricFluidsAnswerTheMergedTesselate", letFabricFluidsAnswerTheMergedTesselate(node));
		changed |= claim(reporter, "letFabricParticleFactoriesReachTheRegisterTheBaseDeclares",
				letFabricParticleFactoriesReachTheRegisterTheBaseDeclares(node));
			changed |= claim(reporter, "letFabricPayloadTypesReachTheMergedCodec", letFabricPayloadTypesReachTheMergedCodec(node));
			changed |= claim(reporter, "giveMinecraftForgesParticleLookupItsFirstVariant", giveMinecraftForgesParticleLookupItsFirstVariant(node));
			changed |= claim(reporter, "dropStubsThatBypassARealSuperclassMethod", dropStubsThatBypassARealSuperclassMethod(node));
			changed |= claim(reporter, "inlineTheSwitchMapTheMergeLost", inlineTheSwitchMapTheMergeLost(node));
			changed |= claim(reporter, "vetoUnjudgeableOverlayConditions", vetoUnjudgeableOverlayConditions(node));
			changed |= claim(reporter, "hideTheLegacyLootModifierIndexFromTheDirectoryScan", hideTheLegacyLootModifierIndexFromTheDirectoryScan(node));
			changed |= claim(reporter, "letModdedFeatureFlagsRegister", letModdedFeatureFlagsRegister(node));
			changed |= claim(reporter, "dropTheKeyModifierSuffixBeforeParsingAKeyName",
					dropTheKeyModifierSuffixBeforeParsingAKeyName(node));
			changed |= claim(reporter, "letTheAtlasLowerItsMipLevelLikeVanilla",
					letTheAtlasLowerItsMipLevelLikeVanilla(node));
			changed |= claim(reporter, "wrapTheStreamsVanillaWraps", wrapTheStreamsVanillaWraps(node));
			changed |= claim(reporter, "returnFromANestedBootstrapBeforeItsTail", returnFromANestedBootstrapBeforeItsTail(node));
		changed |= claim(reporter, "letBothEcosystemsSetBurnTime", letBothEcosystemsSetBurnTime(node));
		changed |= claim(reporter, "letMinecraftForgeSeeSpawnerMobs", letMinecraftForgeSeeSpawnerMobs(node));
		changed |= claim(reporter, "letMinecraftForgeAddPackFinders", letMinecraftForgeAddPackFinders(node));
			changed |= claim(reporter, "routeItemComponentsThroughTheGate", routeItemComponentsThroughTheGate(node));
			changed |= claim(reporter, "answerTheForgeVersionForgeCannotRead", answerTheForgeVersionForgeCannotRead(node));
			changed |= claim(reporter, "giveForgeServerEventsTheNoArgConstructorTheyAreProbedWith", giveForgeServerEventsTheNoArgConstructorTheyAreProbedWith(node));
			changed |= claim(reporter, "delegateAProbedEventsNoArgConstructorToItsOwnShortestOne", delegateAProbedEventsNoArgConstructorToItsOwnShortestOne(node));
			changed |= claim(reporter, "runTheSplashTickOnlyWhenItExists", runTheSplashTickOnlyWhenItExists(node));
			changed |= claim(reporter, "answerTheLoadingOverlayWhenNoEarlyWindowExists", answerTheLoadingOverlayWhenNoEarlyWindowExists(node));
			changed |= claim(reporter, "serveEveryNamespaceTheMergedBaseCarries", serveEveryNamespaceTheMergedBaseCarries(node));
			changed |= claim(reporter, "resolveDeferredHoldersThroughTheWritableRoot", resolveDeferredHoldersThroughTheWritableRoot(node));
			changed |= claim(reporter, "keyTheColourMapByWhatItStores", keyTheColourMapByWhatItStores(node));
			changed |= claim(reporter, "makeTheGeneratedDispatcherTargetsPublic", makeTheGeneratedDispatcherTargetsPublic(node));
		changed |= claim(reporter, "mirrorTheDefaultedRegistriesTheMergeWidened", mirrorTheDefaultedRegistriesTheMergeWidened(node));
		changed |= claim(reporter, "aliasTheVanillaLambdaTheGuestCallsByItsOfficialName", aliasTheVanillaLambdaTheGuestCallsByItsOfficialName(node));
		changed |= claim(reporter, "answerTheStreamCodecCastTheGuestCalls", answerTheStreamCodecCastTheGuestCalls(node));
		changed |= claim(reporter, "readTheStageIdTheGuestRebuiltAsTheIdItAlreadyIs", readTheStageIdTheGuestRebuiltAsTheIdItAlreadyIs(node));
		changed |= claim(reporter, "acceptBothClientExtensionsInItemInitClient", acceptBothClientExtensionsInItemInitClient(node));
			changed |= namedOldLoader && adoptInteropHooksTheBaseStillNamesAfterTheOldLoader(node);

			byte[] result = classBytes;
			if (changed) {
				ClassWriter writer = new ClassWriter(0);
				node.accept(writer);
				result = writer.toByteArray();
			}
			if (namedOldLoader && stillNamesTheOldLoader(result)) {
				// Not fatal here, but it WILL be at link time, in a stack that points at the game rather than at
				// this transformer. Name it while the cause is still legible.
				ForbricLog.error("[Forbric/MergedBaseCompat] %s still names %s after adoption — a reference shape "
								+ "this pass does not rewrite. It will fail to link.",
						className, LEGACY_INTEROP_PACKAGE.replace('/', '.'));
			}
			return result;
		} catch (RuntimeException e) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] could not inspect " + className, e);
			return classBytes;
		}
	}

	/**
	 * Rewrites calls the merged base makes to the kernel's reflective interop hooks under their OLD owner names.
	 *
	 * <p>Older merged bases carry an
	 * {@code INVOKESTATIC net/forbric/loader/impl/compat/ForbricCustomPayloadInterop.findCodec} spliced into the
	 * merged {@code CustomPacketPayload} codec provider. Those three helper classes live in the kernel
	 * ({@code net.forbric.kernel.interop}) and the old loader jars are not on the boot classpath, so the baked-in
	 * owner names do not resolve — the symptom is a {@code NoClassDefFoundError} inside the netty encoder the
	 * moment anything sends a custom payload, i.e. every world join.
	 *
	 * <p><b>This no longer has to be permanent.</b> It used to be, on the grounds that the base-building pipeline
	 * belongs to another repository and keeps emitting the names it knows — but that pipeline is
	 * {@code forbric-kernel/src/tools} in THIS repository, and it now emits
	 * {@code net/forbric/kernel/interop/PayloadInterop} directly. A file built by the current tool needs nothing
	 * from this method; one built by an earlier tool still does.
	 *
	 * <p>So the pass stays, and what it is for changes: not an adaptation between two generations kept alive by
	 * mutual agreement, but a repair for artifacts already on disk that cannot be rebuilt. It should shrink as
	 * those age out and disappear once none of them are left, which is a different thing from it being normal.
	 *
	 * <p>The only shape the builder emits is a method owner. Anything else carrying the legacy prefix — a field
	 * owner, a {@code new}, a class constant — would survive this pass and fail at link time far away from here,
	 * so {@link #stillNamesTheOldLoader} re-reads the finished bytes and says so out loud.
	 */
	private static boolean adoptInteropHooksTheBaseStillNamesAfterTheOldLoader(ClassNode node) {
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (method.instructions == null) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call)) continue;
				String adopted = LEGACY_INTEROP_OWNERS.get(call.owner);
				if (adopted == null) continue;
				call.owner = adopted;
				changed = true;
			}
		}
		if (changed) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] adopted old-loader interop hooks named by %s",
					node.name.replace('/', '.'));
		}
		return changed;
	}

	/** True if {@code classBytes} still mentions the old loader's package anywhere — a link error waiting to happen. */
	static boolean stillNamesTheOldLoader(byte[] classBytes) {
		byte[] needle = LEGACY_INTEROP_PACKAGE.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		outer:
		for (int i = 0; i + needle.length <= classBytes.length; i++) {
			for (int j = 0; j < needle.length; j++) {
				if (classBytes[i + j] != needle[j]) continue outer;
			}
			return true;
		}
		return false;
	}

	private static final String LEGACY_INTEROP_PACKAGE = "net/forbric/loader/impl/";

	private static final String KEY_MAPPING = "net/minecraft/client/KeyMapping";
	private static final String MF_CONTEXT = "Lnet/minecraftforge/client/settings/IKeyConflictContext;";
	private static final String NEO_CONTEXT = "Lnet/neoforged/neoforge/client/settings/IKeyConflictContext;";
	private static final String MF_MODIFIER = "Lnet/minecraftforge/client/settings/KeyModifier;";
	private static final String NEO_MODIFIER = "Lnet/neoforged/neoforge/client/settings/KeyModifier;";
	private static final String INPUT_KEY = "Lcom/mojang/blaze3d/platform/InputConstants$Key;";
	private static final String KERNEL_KEYS = "net/forbric/kernel/runtime/KernelForgeKeyBindings";

	private static final String PARTICLE_RESOURCES = "net/minecraft/client/particle/ParticleResources";


	private static final String KERNEL_NEO_WORLDGEN = "net/forbric/kernel/runtime/KernelNeoWorldgen";
	private static final String KERNEL_FUEL_VALUES = "net/forbric/kernel/runtime/KernelFuelValues";
	private static final String KERNEL_SPAWNER_FINALIZE = "net/forbric/kernel/runtime/KernelSpawnerFinalize";
	private static final String KERNEL_PACK_FINDERS = "net/forbric/kernel/runtime/KernelPackFinders";
	private static final String NEO_RESOURCE_PACK_LOADER = "net/neoforged/neoforge/resource/ResourcePackLoader";
	private static final String BASE_SPAWNER = "net/minecraft/world/level/BaseSpawner";
	private static final String NEO_EVENT_HOOKS = "net/neoforged/neoforge/event/EventHooks";
	private static final String FUEL_VALUES = "net/minecraft/world/level/block/entity/FuelValues";
	private static final String FORGE_BURN_TIME_DESC =
			"(Lnet/minecraft/world/item/ItemStack;ILnet/minecraft/world/item/crafting/RecipeType;)I";
	private static final String KERNEL_BURN_TIME_DESC =
			"(Lnet/minecraft/world/item/ItemStack;ILnet/minecraft/world/item/crafting/RecipeType;"
					+ "Lnet/minecraft/world/level/block/entity/FuelValues;)I";
	private static final String MONSTER_ROOM_FEATURE = "net/minecraft/world/level/levelgen/feature/MonsterRoomFeature";
	private static final String MONSTER_ROOM_HOOKS = "net/neoforged/neoforge/common/MonsterRoomHooks";
	private static final String RANDOM_MONSTER_ROOM_MOB =
			"(Lnet/minecraft/util/RandomSource;)Lnet/minecraft/world/entity/EntityType;";
	private static final String NEO_SERVER_LIFECYCLE_HOOKS = "net/neoforged/neoforge/server/ServerLifecycleHooks";
	private static final String RUN_MODIFIERS = "(Lnet/minecraft/server/MinecraftServer;)V";

	private static final String ICONDITION = ForeignType.ICONDITION.internal(Ecosystem.NEOFORGE);
	private static final String CODEC_DESC = "Lcom/mojang/serialization/Codec;";
	private static final String KERNEL_NEO_CONDITIONS = "net/forbric/kernel/runtime/KernelNeoConditions";
	private static final String FORGE_ICONDITION = ForeignType.ICONDITION.internal(Ecosystem.FORGE);
	private static final String KERNEL_FORGE_CONDITIONS = "net/forbric/kernel/runtime/KernelForgeConditions";
	private static final String KERNEL_FORGE_RELOAD = "net/forbric/kernel/runtime/KernelForgeReload";
	private static final String KERNEL_FORGE_INGREDIENTS = "net/forbric/kernel/runtime/KernelForgeIngredients";
	private static final String KERNEL_FORGE_FLUIDS = "net/forbric/kernel/runtime/KernelForgeFluids";
	private static final String KERNEL_FABRIC_FLUIDS = "net/forbric/kernel/runtime/KernelFabricFluids";
	/** fabric-particles-v1's own implementation of {@code ParticleFactoryRegistry}: it stores a provider by
	 *  particle-type id in {@code ParticleEngine.providers}. */
	private static final String FABRIC_PARTICLE_FACTORIES =
			"net/fabricmc/fabric/impl/client/particle/ParticleFactoryRegistryImpl$DirectParticleFactoryRegistry";
	/** The accessor interface that implementation casts the engine to, and that cannot bind on this base. */
	private static final String PARTICLE_MANAGER_ACCESSOR =
			"net/fabricmc/fabric/mixin/client/particle/ParticleManagerAccessor";
	private static final String PARTICLE_ENGINE = "net/minecraft/client/particle/ParticleEngine";
	private static final String PARTICLE_ENGINE_DESC = "Lnet/minecraft/client/particle/ParticleEngine;";
	private static final String PARTICLE_TYPE = "Lnet/minecraft/core/particles/ParticleType;";
	private static final String PARTICLE_PROVIDER = "Lnet/minecraft/client/particle/ParticleProvider;";
	private static final String PARTICLE_FACTORIES_DESC = "(" + PARTICLE_TYPE + PARTICLE_PROVIDER + ")V";
	private static final String FLUID_RENDERER = "net/minecraft/client/renderer/block/FluidRenderer";
	/** 1.21.1's fluid renderer: the class the merge gave Fabric's five fluid handlers no seam in. */
	private static final String LIQUID_BLOCK_RENDERER = "net/minecraft/client/renderer/block/LiquidBlockRenderer";
	private static final String SPRITE = "Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;";
	private static final String SPRITE_ARRAY = "[" + SPRITE;
	private static final String FLUID_MODEL = "Lnet/minecraft/client/renderer/block/FluidModel;";
	private static final String FLUID_STATE = "Lnet/minecraft/world/level/material/FluidState;";
	private static final String TESSELATE_DESC = "(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
			+ "Lnet/minecraft/client/renderer/block/FluidRenderer$Output;Lnet/minecraft/world/level/block/state/BlockState;"
			+ FLUID_STATE + ")V";
	private static final String FLUID_MODEL_FUNNEL_DESC = "(" + FLUID_MODEL + FLUID_STATE
			+ "Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)" + FLUID_MODEL;
	private static final String LBR_TESSELATE_DESC = "(Lnet/minecraft/world/level/BlockAndTintGetter;"
			+ "Lnet/minecraft/core/BlockPos;Lcom/mojang/blaze3d/vertex/VertexConsumer;"
			+ "Lnet/minecraft/world/level/block/state/BlockState;" + FLUID_STATE + ")V";
	private static final String NEO_FLUID_SPRITE_CACHE = "net/neoforged/neoforge/client/textures/FluidSpriteCache";
	private static final String NEO_SPRITES_DESC = "(Lnet/minecraft/world/level/BlockAndTintGetter;"
			+ "Lnet/minecraft/core/BlockPos;" + FLUID_STATE + ")" + SPRITE_ARRAY;
	private static final String NEO_FLUID_EXTENSIONS =
			"net/neoforged/neoforge/client/extensions/common/IClientFluidTypeExtensions";
	private static final String NEO_TINT_DESC = "(" + FLUID_STATE
			+ "Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I";
	/** The bridge that supplies the payload-type provider fabric's two codec wrappers would have installed. */
	private static final String KERNEL_FABRIC_PAYLOADS = "net/forbric/kernel/runtime/KernelFabricPayloads";
	/** The two packets whose {@code <clinit>} builds a custom-payload codec, and the class it is built by. */
	private static final String SERVERBOUND_CUSTOM_PAYLOAD =
			"net/minecraft/network/protocol/common/ServerboundCustomPayloadPacket";
	private static final String CLIENTBOUND_CUSTOM_PAYLOAD =
			"net/minecraft/network/protocol/common/ClientboundCustomPayloadPacket";
	private static final String CUSTOM_PAYLOAD = "net/minecraft/network/protocol/common/custom/CustomPacketPayload";
	/** NeoForge's overload — the one this base's two packet classes call, and the one vanilla and Forge do not. */
	private static final String NEO_CUSTOM_PAYLOAD_CODEC_DESC =
			"(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;"
					+ "Lnet/minecraft/network/ConnectionProtocol;Lnet/minecraft/network/protocol/PacketFlow;)"
					+ "Lnet/minecraft/network/codec/StreamCodec;";
	private static final String WEIGHTED_VARIANTS = "net/minecraft/client/renderer/block/dispatch/WeightedVariants";
	private static final String BLOCK_STATE_MODEL = "net/minecraft/client/renderer/block/dispatch/BlockStateModel";
	/** NeoForge-only: MinecraftForge composes its ingredient codec in ForgeHooks, so ForeignType has no pair. */
	private static final String NEO_INGREDIENT_CODECS = "net/neoforged/neoforge/common/crafting/IngredientCodecs";
	/** 1.21.1 builds the ingredient codec here instead, and stores it into CODEC and CODEC_NONEMPTY both. */
	private static final String NEO_CRAFTING_HELPER = "net/neoforged/neoforge/common/crafting/CraftingHelper";
	static final String BOOL_TO_CODEC = "(Z)Lcom/mojang/serialization/Codec;";
	static final String CODEC_TO_CODEC = "(Lcom/mojang/serialization/Codec;)Lcom/mojang/serialization/Codec;";
	private static final String BOOTSTRAP = "net/minecraft/server/Bootstrap";
	private static final String RELOADABLE_SERVER_RESOURCES = "net/minecraft/server/ReloadableServerResources";
	private static final String RELOAD_HOOK_DESC = "(L" + RELOADABLE_SERVER_RESOURCES
			+ ";Lnet/minecraft/core/RegistryAccess;Ljava/util/Map;)Ljava/util/List;";
	/** The carrier's own reload event; NeoForge's twin has a different name, so ForeignType has no pair. */
	private static final String FORGE_RELOAD_EVENT = "net/minecraftforge/event/AddReloadListenerEvent";
	private static final String FORGE_CONDITION_CONTEXT_DESC = "()L" + FORGE_ICONDITION + "$IContext;";
	private static final String JSON_RELOAD_LISTENER = "net/minecraft/server/packs/resources/SimpleJsonResourceReloadListener";
	private static final String DATA_RESULT = "Lcom/mojang/serialization/DataResult;";

	private static final String CONDITIONAL_OPS = "net/neoforged/neoforge/common/conditions/ConditionalOps";
	private static final String CONDITIONAL_FACTORY =
			"(Lcom/mojang/serialization/Codec;Ljava/lang/String;)Lcom/mojang/serialization/Codec;";
	private static final String KERNEL_FABRIC_CONDITIONS = "net/forbric/kernel/runtime/KernelFabricConditions";

	private static final String DEFAULT_ATTRIBUTES = "net/minecraft/world/entity/ai/attributes/DefaultAttributes";
	private static final String NEO_COMMON_HOOKS = "net/neoforged/neoforge/common/CommonHooks";
	private static final String ATTRIBUTES_VIEW = "()Ljava/util/Map;";
	private static final String KERNEL_FORGE_ATTRIBUTES = "net/forbric/kernel/runtime/KernelForgeAttributes";

	private static final String ADD_CLIENT_RELOAD_LISTENERS =
			"net/neoforged/neoforge/client/event/AddClientReloadListenersEvent";
	private static final String VANILLA_CLIENT_LISTENERS =
			"net/neoforged/neoforge/client/resources/VanillaClientListeners";
	private static final String NAME_FOR_CLASS =
			"(Ljava/lang/Class;)Lnet/minecraft/resources/Identifier;";
	private static final String KERNEL_RELOAD_NAMES = "net/forbric/kernel/runtime/KernelClientReloadNames";
	/** NeoForge's retyping of vanilla's {@code providers}: the one the merged {@code <init>} actually writes. */
	/**
	 * The classes MinecraftForge rooted its capability system at, and the merge rooted at NeoForge's attachment
	 * holder instead. {@code LevelChunk} is absent on purpose: it kept both methods through the merge.
	 */
	private static final java.util.Set<String> CAPABILITY_ROOTS = java.util.Set.of(
			"net/minecraft/world/entity/Entity",
			"net/minecraft/world/level/block/entity/BlockEntity",
			"net/minecraft/world/level/Level");
	/** {@code org.slf4j.Logger}, the one unwritten static the merge leaves that has an obvious correct value. */
	private static final String LOGGER_DESC = "Lorg/slf4j/Logger;";
	/** The two names the one resource-id type carries across the lines this transformer serves. */
	private static final Set<String> ID_TYPES = Set.of("net/minecraft/resources/ResourceLocation",
			"net/minecraft/resources/Identifier");
	/** {@code EntitySpawnReason}, the type of both of the merged {@code Mob}'s spawn fields. */
	private static final String SPAWN_REASON = "Lnet/minecraft/world/entity/EntitySpawnReason;";
	private static final String NAME_KEYED = "Ljava/util/Map;";
	/** Vanilla's own descriptor for it, and the one fabric-api reads. */
	private static final String ID_KEYED = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;";
	private static final String KERNEL_PARTICLES = "net/forbric/kernel/runtime/KernelParticleProviders";
	private static final String KERNEL_KEY_MAPPING_MAP = "net/forbric/kernel/runtime/KernelKeyMappingMap";
	/** Old owner → the kernel class that now carries the method, for hooks the merged base still names. */
	private static final Map<String, String> LEGACY_INTEROP_OWNERS = Map.of(
			"net/forbric/loader/impl/compat/ForbricCustomPayloadInterop", "net/forbric/kernel/interop/PayloadInterop",
			"net/forbric/loader/impl/forge/runtime/ForbricClientShutdown", "net/forbric/kernel/interop/ClientShutdown",
			"net/forbric/loader/impl/forge/runtime/ForbricForgeRuntimeInterop",
			"net/forbric/kernel/interop/ForgeRuntimeInterop");

	private static boolean repairLambdaBootstrapHandles(ClassNode node) {
		Map<String, MethodNode> methods = new HashMap<>();
		for (MethodNode method : node.methods) {
			methods.put(method.name + method.desc, method);
		}

		boolean changed = false;
		for (MethodNode caller : node.methods) {
			for (AbstractInsnNode insn = caller.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof InvokeDynamicInsnNode indy) || indy.bsmArgs == null) continue;
				for (int i = 0; i < indy.bsmArgs.length; i++) {
					if (!(indy.bsmArgs[i] instanceof Handle handle)) continue;
					Handle repaired = repairLambdaHandle(node, methods, caller, indy, handle);
					if (repaired == handle) continue;
					indy.bsmArgs[i] = repaired;
					changed = true;
				}
			}
		}
		return changed;
	}

	/**
	 * Gives merged {@code BlockState} its own {@code getAppearance}, because it inherits TWO.
	 *
	 * <p>The merged class declares {@code IBlockStateExtension} (NeoForge) and {@code IForgeBlockState}
	 * (MinecraftForge); fabric-api's mixin then adds {@code FabricBlockState}. NeoForge's and Fabric's both
	 * carry a {@code default getAppearance} with a byte-identical descriptor, neither overrides the other, and
	 * the class declares nothing — so the JVM refuses to choose and the FIRST caller dies:
	 * <pre>
	 * java.lang.IncompatibleClassChangeError: Conflicting default methods:
	 *   net/neoforged/neoforge/common/extensions/IBlockStateExtension.getAppearance
	 *   net/fabricmc/fabric/api/block/v1/FabricBlockState.getAppearance
	 *   at BlockState.getAppearance
	 *   at me.pepperbell.continuity.client.model.CtmBlockStateModel.emitQuads
	 * </pre>
	 * Measured on the reporting instance the moment connected textures were switched on — Continuity is a
	 * connected-texture mod, so asking a neighbour what it LOOKS like is the one thing it does, and nothing else
	 * in a 28-mod pack had ever called this method. On either loader alone only one default exists and the
	 * conflict cannot arise.
	 *
	 * <p>The body is written out rather than delegated to one side, because neither side is a choice: both
	 * defaults are {@code this.getBlock().getAppearance(this, level, pos, direction, queryState, queryPos)},
	 * differing only in how they obtain {@code this} (NeoForge through {@code self()}, Fabric through a
	 * {@code checkcast}). Writing it directly also means the resolver does not depend on which of the two
	 * interfaces is present at transform time — and fabric-api's is NOT, since a mixin adds it later.
	 */
	/**
	 * The same conflict one level down, on {@code Block} — and the level that actually crashed.
	 *
	 * <p>Giving {@code BlockState} its own {@code getAppearance} was correct and it works: it resolves and
	 * delegates to {@code getBlock().getAppearance(...)}. That delegate is where the SECOND copy of the same
	 * defect lives. {@code Block} declares {@code IBlockExtension} (NeoForge) and {@code IForgeBlock}
	 * (MinecraftForge); fabric-api's mixin adds {@code FabricBlock}; NeoForge's and Fabric's both default
	 * {@code getAppearance} with the same descriptor and {@code Block} declares neither, so every subclass that
	 * does not override it inherits two defaults:
	 * <pre>
	 * java.lang.IncompatibleClassChangeError: Conflicting default methods:
	 *   net/neoforged/neoforge/common/extensions/IBlockExtension.getAppearance
	 *   net/fabricmc/fabric/api/block/v1/FabricBlock.getAppearance
	 *   at MudBlock.getAppearance
	 *   at BlockState.getAppearance   &lt;- the first repair, working
	 * </pre>
	 * Measured on the reporting instance the day after the first half shipped. Fixing one frame of a crash and
	 * not asking whether the frame below it has the same shape is what made this two crashes instead of one.
	 *
	 * <p>The family is now closed rather than patched twice. Census of the two interface pairs on this carrier:
	 * {@code IBlockExtension} declares 64 defaults and {@code FabricBlock} 2; {@code IBlockStateExtension} 61
	 * and {@code FabricBlockState} 2; the ONLY name declared default by both sides, in either pair, is
	 * {@code getAppearance}. There is no third one waiting.
	 *
	 * <p>Both defaults here are literally {@code aload_1; areturn} — return the state you were asked about — so
	 * again there is no side to choose, and writing the body out keeps the resolver independent of which
	 * interface is present when the transformer runs.
	 */
	/**
	 * Restores {@code Bootstrap.bootStrap()}'s call to its own {@code wrapStreams()}, which routes
	 * {@code System.out}/{@code System.err} into log4j.
	 *
	 * <p>Vanilla calls it as the last thing bootstrap does. NeoForge's patch spends that exact slot on
	 * {@code GameData.vanillaSnapshot()} instead, and the byte merge kept NeoForge's half — so the merged
	 * {@code bootStrap()} runs the snapshot and never wraps the streams. Measured: stock 26.2 has
	 * {@code invokestatic wrapStreams:()V} at bci 81; in the merged base the ONLY class mentioning
	 * {@code wrapStreams} is {@code Bootstrap} itself, and inside it the only mention is the declaration.
	 * The method's body survived the merge intact — it still builds {@code LoggedPrintStream("STDOUT")} and
	 * calls {@code System.setOut} — so nothing needs writing, only calling.
	 *
	 * <p>What it costs while dead: every line a mod PRINTS instead of logging is gone. Not degraded, not
	 * misfiled — absent. MouseTweaks writes its entire diagnostic output through {@code System.out}, so a
	 * player told to turn on its debug mode produces a log with nothing in it, and the silence reads as
	 * "the mod said nothing" rather than "nobody was listening". Any mod printing a stack trace to stderr
	 * disappears the same way.
	 *
	 * <p>Both halves are kept. The snapshot is NeoForge's and it stays exactly where NeoForge put it; the
	 * wrap goes after it, at vanilla's position relative to {@code bootstrapDuration}. Restoring one
	 * ecosystem's line must not cost the other's — that is the merge failure this repair is undoing, and
	 * doing it in reverse would be no better.
	 */
	private static boolean wrapTheStreamsVanillaWraps(ClassNode node) {
		if (!BOOTSTRAP.equals(node.name) || node.methods == null) return false;
		if (!hasMethod(node, "wrapStreams", "()V")) return false;

		MethodNode bootStrap = null;
		for (MethodNode method : node.methods) {
			if ("bootStrap".equals(method.name) && "()V".equals(method.desc)) bootStrap = method;
		}
		if (bootStrap == null || bootStrap.instructions == null) return false;

		// Already calling it (a future base that keeps vanilla's line) — this repair is then a no-op, and must
		// report itself as one rather than inserting a second wrap that would nest the streams twice.
		for (AbstractInsnNode insn : bootStrap.instructions) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					&& BOOTSTRAP.equals(call.owner) && "wrapStreams".equals(call.name)) {
				return false;
			}
		}

		// Vanilla's position: immediately before bootstrapDuration is written, which is the last thing the
		// method does. Anchoring on that field write rather than on the preceding call keeps the insertion
		// correct whichever ecosystem's calls precede it.
		AbstractInsnNode anchor = null;
		for (AbstractInsnNode insn : bootStrap.instructions) {
			if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC
					&& BOOTSTRAP.equals(field.owner) && "bootstrapDuration".equals(field.name)) {
				anchor = insn;
				break;
			}
		}
		if (anchor == null) return false;

		bootStrap.instructions.insertBefore(anchor,
				new MethodInsnNode(Opcodes.INVOKESTATIC, BOOTSTRAP, "wrapStreams", "()V", false));
		bootStrap.maxStack = Math.max(bootStrap.maxStack, 2);

		ForbricLog.warn("[Forbric/MergedBaseCompat] Bootstrap now wraps System.out/System.err into log4j again "
				+ "— NeoForge's patch spends vanilla's wrapStreams() slot on GameData.vanillaSnapshot() and the "
				+ "merge kept only that half, so every line a mod PRINTED rather than logged was absent from the "
				+ "log entirely (a mod's own debug mode produced a log with nothing in it). Both calls now run");
		return true;
	}

	/**
	 * Gives {@code Bootstrap.bootStrap()}'s already-bootstrapped path its own {@code return}, ahead of the body, so
	 * the method's last {@code return} — the one a mixin's {@code @At("TAIL")} names — is reached only by the call
	 * that actually bootstrapped.
	 *
	 * <p>Vanilla's shape is {@code if (!isBootstrapped) { isBootstrapped = true; ... } return;}: one return, reached
	 * by every call. On vanilla and on Fabric that is one call per process ({@code Main.main} / the client's
	 * {@code Main}), so a mod injecting at TAIL runs once, after bootstrap. The merged game also carries
	 * MinecraftForge's {@code ForgeRegistries.<clinit>}, whose {@code init()} calls {@code Bootstrap.bootStrap()}
	 * to make sure bootstrap has happened — and it is first touched from INSIDE bootstrap, while {@code Items}
	 * constructs a bucket. {@code isBootstrapped} is already true there, the nested call skips the body and falls
	 * through to the same return, and every TAIL handler runs half-way through bootstrap and then again at its
	 * end. Measured with {@code -Xlog:class+init}: {@code ForgeRegistries} initialises between {@code BucketItem}
	 * and cristellib's {@code CristelLib}; cristellib's TAIL handler freezes its pack registry and config data the
	 * first time and throws "Cannot set Auto Config data twice" the second, and the server does not start.
	 *
	 * <p>Only TAIL changes. The early return is still a return, so an {@code @At("RETURN")} handler still sees
	 * every call; HEAD is untouched; the body and the call that runs it are exactly what they were.
	 */
	private static boolean returnFromANestedBootstrapBeforeItsTail(ClassNode node) {
		if (!BOOTSTRAP.equals(node.name) || node.methods == null) return false;
		MethodNode bootStrap = null;
		for (MethodNode method : node.methods) {
			if ("bootStrap".equals(method.name) && "()V".equals(method.desc)) bootStrap = method;
		}
		if (bootStrap == null || bootStrap.instructions == null) return false;

		// The guard: the first real instructions are GETSTATIC isBootstrapped; IFNE skip.
		AbstractInsnNode first = realAfter(bootStrap.instructions.getFirst(), true);
		if (!(first instanceof FieldInsnNode read) || read.getOpcode() != Opcodes.GETSTATIC
				|| !BOOTSTRAP.equals(read.owner) || !"isBootstrapped".equals(read.name) || !"Z".equals(read.desc)) {
			return false;
		}
		AbstractInsnNode next = realAfter(first.getNext(), true);
		// Already repaired (IFEQ body; RETURN) or a base that returns early itself: nothing to do.
		if (!(next instanceof JumpInsnNode guard) || guard.getOpcode() != Opcodes.IFNE) return false;

		// The guard must skip to the method's LAST return, or this is not the shape the repair is about.
		AbstractInsnNode skipped = realAfter(guard.label, true);
		AbstractInsnNode lastReturn = null;
		for (AbstractInsnNode insn = bootStrap.instructions.getLast(); insn != null; insn = insn.getPrevious()) {
			if (insn.getOpcode() == Opcodes.RETURN) { lastReturn = insn; break; }
		}
		if (skipped == null || skipped != lastReturn) return false;

		LabelNode body = new LabelNode();
		InsnList early = new InsnList();
		early.add(new InsnNode(Opcodes.RETURN));
		early.add(body);
		// Method entry's frame: a static no-argument method, nothing on the stack.
		early.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		bootStrap.instructions.insert(guard, early);
		guard.setOpcode(Opcodes.IFEQ);
		guard.label = body;

		ForbricLog.info("[Forbric/MergedBaseCompat] Bootstrap.bootStrap() returns before its TAIL when bootstrap has "
				+ "already begun — MinecraftForge's ForgeRegistries calls it again from inside the first call, which ran "
				+ "every TAIL handler twice, the first time half-way through bootstrap");
		return true;
	}

	/** The first instruction at or after {@code from} that is not a label, line number or frame. */
	private static AbstractInsnNode realAfter(AbstractInsnNode from, boolean inclusive) {
		AbstractInsnNode insn = inclusive ? from : (from == null ? null : from.getNext());
		while (insn != null && insn.getOpcode() < 0) insn = insn.getNext();
		return insn;
	}

	private static boolean addBlockAppearanceResolver(ClassNode node) {
		String desc = "(Lnet/minecraft/world/level/block/state/BlockState;"
				+ "Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;"
				+ "Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;"
				+ "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;";
		// Only supply the method if the class has NONE by that name. The descriptor below is 26.2's, and on a
		// line whose Block/BlockState already declare getAppearance with a DIFFERENT parameter type the
		// hasMethod(exact-descriptor) test below is always false -- so the repair used to append a method naming
		// BlockAndLightGetter, a class 1.21.1 does not have, and the class failed to load with
		// NoClassDefFoundError the first time anything touched it.
		//
		// Measured: 1.21.1 Block.getAppearance(BlockState, BlockAndTintGetter, BlockPos, Direction, BlockState,
		// BlockPos) EXISTS and 26.2's Block has no getAppearance at all, which is exactly what this repair is
		// for. Checking by NAME instead of by descriptor makes the decision about whether the method is missing
		// rather than about how its parameter is spelled.
		for (MethodNode existing : node.methods) {
			if ("getAppearance".equals(existing.name)) return false;
		}

		MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "getAppearance", desc, null, null);
		method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		method.instructions.add(new InsnNode(Opcodes.ARETURN));
		method.maxStack = 1;
		method.maxLocals = 7;
		node.methods.add(method);

		ForbricLog.warn("[Forbric/MergedBaseCompat] gave Block its own getAppearance — NeoForge's and fabric-api's "
				+ "interfaces both default it identically and neither wins, so every block subclass that does not "
				+ "override it died on IncompatibleClassChangeError the moment a connected-texture mod asked what "
				+ "a neighbour looks like");
		return true;
	}

	private static boolean addBlockStateAppearanceResolver(ClassNode node) {
		if ("net/minecraft/world/level/block/Block".equals(node.name)) return addBlockAppearanceResolver(node);
		if (!"net/minecraft/world/level/block/state/BlockState".equals(node.name)) return false;

		String desc = "(Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;"
				+ "Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;"
				+ "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;";
		// Only supply the method if the class has NONE by that name. The descriptor below is 26.2's, and on a
		// line whose Block/BlockState already declare getAppearance with a DIFFERENT parameter type the
		// hasMethod(exact-descriptor) test below is always false -- so the repair used to append a method naming
		// BlockAndLightGetter, a class 1.21.1 does not have, and the class failed to load with
		// NoClassDefFoundError the first time anything touched it.
		//
		// Measured: 1.21.1 Block.getAppearance(BlockState, BlockAndTintGetter, BlockPos, Direction, BlockState,
		// BlockPos) EXISTS and 26.2's Block has no getAppearance at all, which is exactly what this repair is
		// for. Checking by NAME instead of by descriptor makes the decision about whether the method is missing
		// rather than about how its parameter is spelled.
		for (MethodNode existing : node.methods) {
			if ("getAppearance".equals(existing.name)) return false;
		}

		MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "getAppearance", desc, null, null);
		method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
				"net/minecraft/world/level/block/state/BlockState", "getBlock",
				"()Lnet/minecraft/world/level/block/Block;", false));
		for (int slot = 0; slot <= 5; slot++) method.instructions.add(new VarInsnNode(Opcodes.ALOAD, slot));
		method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
				"net/minecraft/world/level/block/Block", "getAppearance",
				"(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/BlockAndLightGetter;"
						+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;"
						+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)"
						+ "Lnet/minecraft/world/level/block/state/BlockState;", false));
		method.instructions.add(new InsnNode(Opcodes.ARETURN));
		// receiver + the six arguments of Block.getAppearance
		method.maxStack = 7;
		method.maxLocals = 6;
		node.methods.add(method);

		ForbricLog.warn("[Forbric/MergedBaseCompat] gave BlockState its own getAppearance — NeoForge's and "
				+ "fabric-api's interfaces both default it with the same descriptor and neither wins, so the "
				+ "first mod to ask a neighbour what it looks like (a connected-texture mod) died on "
				+ "IncompatibleClassChangeError. Both defaults are the same call, so this is that call");
		return true;
	}

	private static boolean addBlockStateModelConflictResolvers(ClassNode node) {
		if (!"net/minecraft/client/renderer/block/dispatch/BlockStateModel".equals(node.name)) return false;

		boolean changed = false;
		if (!hasMethod(node, "createGeometryKey",
				"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
						+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/util/RandomSource;)"
						+ "Ljava/lang/Object;")) {
			MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "createGeometryKey",
					"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
							+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/util/RandomSource;)"
							+ "Ljava/lang/Object;",
					null, null);
			method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			method.instructions.add(new InsnNode(Opcodes.ARETURN));
			method.maxStack = 1;
			method.maxLocals = 5;
			node.methods.add(method);
			changed = true;
		}

		if (!hasMethod(node, "particleMaterial",
				"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
						+ "Lnet/minecraft/world/level/block/state/BlockState;)"
						+ "Lnet/minecraft/client/resources/model/sprite/Material$Baked;")) {
			MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "particleMaterial",
					"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
							+ "Lnet/minecraft/world/level/block/state/BlockState;)"
							+ "Lnet/minecraft/client/resources/model/sprite/Material$Baked;",
					null, null);
			method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			method.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,
					"net/minecraft/client/renderer/block/dispatch/BlockStateModel",
					"particleMaterial",
					"()Lnet/minecraft/client/resources/model/sprite/Material$Baked;",
					true));
			method.instructions.add(new InsnNode(Opcodes.ARETURN));
			method.maxStack = 1;
			method.maxLocals = 4;
			node.methods.add(method);
			changed = true;
		}

		if (!hasMethod(node, "materialFlags",
				"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
						+ "Lnet/minecraft/world/level/block/state/BlockState;)I")) {
			MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "materialFlags",
					"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
							+ "Lnet/minecraft/world/level/block/state/BlockState;)I",
					null, null);
			method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			method.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE,
					"net/minecraft/client/renderer/block/dispatch/BlockStateModel",
					"materialFlags", "()I", true));
			method.instructions.add(new InsnNode(Opcodes.IRETURN));
			method.maxStack = 1;
			method.maxLocals = 4;
			node.methods.add(method);
			changed = true;
		}

		if (changed) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] added BlockStateModel default-method conflict resolvers");
		}
		return changed;
	}

	/**
	 * Gives {@code CompoundTag} back the {@code builder()} static every {@code IForgeBlockPos.toCompoundTag()} and
	 * {@code ForgeHooks.createEmptyStructure} links against.
	 *
	 * <p>Genuine Forge patches {@code public static INBTBuilder$Builder builder()} into {@code CompoundTag} with a
	 * body that {@code new}s {@code CompoundTag$1} — an anonymous class the byte merge could not carry, because the
	 * merged {@code CompoundTag$1} is a DIFFERENT anonymous class (the "pipeline-divergent anonymous sibling" in
	 * merge-conflicts.txt). So the method was dropped whole, and a Forge mod is one ordinary call away from
	 * {@code NoSuchMethodError} with a stack that names the mod, not the merge.
	 *
	 * <p>The body emitted here is not Forge's: it is {@code INBTBuilder.nbt()}'s own four instructions
	 * ({@code NEW INBTBuilder$Builder; DUP; INVOKESPECIAL <init>; ARETURN}), which is what Forge's
	 * {@code CompoundTag$1.nbt()} reduces to — the anonymous class only existed to implement the interface. Nothing
	 * is invented: the carrier type is real, its no-arg constructor is public, and the descriptor is the one the
	 * carrier's call sites carry. {@link ForeignType} does not apply: NeoForge has no {@code CompoundTag.builder}.
	 * A rebuilt base that carries the method makes this stand down.
	 */
	/**
	 * Gives MinecraftForge's {@code ClientPlayerNetworkEvent.LoggingIn} the no-argument constructor the event bus
	 * needs to enumerate its listeners.
	 *
	 * <p>MEASURED FAILURE this fixes: connecting to a server died in
	 * {@code RuntimeException: Error computing listener list for ...ClientPlayerNetworkEvent$LoggingIn} with
	 * {@code Caused by: NoSuchMethodException: ...$LoggingIn.<init>()}. That class has only the three-argument
	 * constructor {@code (MultiPlayerGameMode, LocalPlayer, Connection)}, and Forge's bus subclasses an event to
	 * reflect over it. Because {@code ForgeMod} subscribes to this event, its construction threw
	 * {@code InvocationTargetException}, the traditional-Forge baseline never came up, no {@code forge:*} registry was
	 * created, and the first {@code forge:ingredient_serializers} lookup disconnected the player.
	 *
	 * <p>The synthesized constructor passes nulls to the superclass, which is safe here because the instance exists
	 * only for the bus to read the event class off it; nothing calls {@code getPlayer()} or {@code getConnection()} on
	 * that throwaway. 26.2 does not ship this class at all, so the guard on the class name keeps it inert there.
	 */
	private static final String FORGE_CLIENT_PLAYER_LOGGING_IN = "net/minecraftforge/client/event/ClientPlayerNetworkEvent$LoggingIn";

	private static boolean addMissingNoArgToForgeClientPlayerEvent(ClassNode node) {
		if (!FORGE_CLIENT_PLAYER_LOGGING_IN.equals(node.name)) return false;
		if (hasMethod(node, "<init>", "()V")) return false;
		MethodNode ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		ctor.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		ctor.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		ctor.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		ctor.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, node.superName, "<init>",
				"(Lnet/minecraft/client/multiplayer/MultiPlayerGameMode;Lnet/minecraft/client/player/LocalPlayer;"
						+ "Lnet/minecraft/network/Connection;)V", false));
		ctor.instructions.add(new InsnNode(Opcodes.RETURN));
		ctor.maxStack = 4;
		ctor.maxLocals = 1;
		node.methods.add(ctor);
		ForbricLog.warn("[Forbric/MergedBaseCompat] ClientPlayerNetworkEvent$LoggingIn.<init>() — 1 constructor added: "
				+ "Forge's bus reflects over this event and only the 3-arg form exists, so computing its listener list "
				+ "threw NoSuchMethodException, ForgeMod never constructed, and connecting to a server disconnected on "
				+ "the missing forge:ingredient_serializers registry");
		return true;
	}

	private static boolean addTheMissingNbtBuilderFactory(ClassNode node) {
		if (!"net/minecraft/nbt/CompoundTag".equals(node.name)) return false;
		if (hasMethod(node, "builder", NBT_BUILDER_FACTORY_DESC)) return false;

		MethodNode factory = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "builder",
				NBT_BUILDER_FACTORY_DESC, null, null);
		factory.instructions.add(new TypeInsnNode(Opcodes.NEW, FORGE_NBT_BUILDER));
		factory.instructions.add(new InsnNode(Opcodes.DUP));
		factory.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, FORGE_NBT_BUILDER, "<init>", "()V", false));
		factory.instructions.add(new InsnNode(Opcodes.ARETURN));
		factory.maxStack = 2;
		factory.maxLocals = 0;
		node.methods.add(factory);
		ForbricLog.warn("[Forbric/MergedBaseCompat] CompoundTag.builder() — 1 method added: genuine Forge's body news "
				+ "CompoundTag$1, an anonymous class the merge could not carry (the merged CompoundTag$1 is a different "
				+ "class), so the body emitted is INBTBuilder.nbt()'s own; IForgeBlockPos.toCompoundTag() and "
				+ "ForgeHooks.createEmptyStructure link again");
		return true;
	}

	/**
	 * Posts MinecraftForge's {@code AddReloadListenerEvent} from the merged server reload.
	 *
	 * <p>Merged {@code ReloadableServerResources.lambda$loadResources$2} calls only NeoForge's
	 * {@code EventHooks.onResourceReload}; the merged base names Forge's event nowhere. One owner redirect, same
	 * name and descriptor, to {@code KernelForgeReload.onResourceReload}, whose body calls NeoForge's hook and then
	 * the carrier's own {@code ForgeEventFactory.onResourceReload}. Exactly one call site is expected; more means
	 * an unrecognised base and the repair stands down whole. Idempotent: a second pass finds no NeoForge-owned call.
	 * The kill switch lives in the helper ({@code -Dforbric.forgeReloadListeners=off}), so the redirect is inert
	 * rather than absent when it is off.
	 */
	/** Either shape of the hook: 26.2 passes the active conditions map as a third argument, 1.21.1 passes two. */
	private static boolean reloadHookShape(String desc) {
		return desc.startsWith("(L" + RELOADABLE_SERVER_RESOURCES + ";") && desc.endsWith(")Ljava/util/List;");
	}

	private static boolean postMinecraftForgesReloadListenerEvent(ClassNode node) {		if (!RELOADABLE_SERVER_RESOURCES.equals(node.name)) return false;
		// Some bases already post MinecraftForge's own event from this class (1.21.1 calls ForgeEventFactory's
		// onResourceReload next to NeoForge's hook). Redirecting then would post it twice, which is worse than the
		// silence this repair exists to fix, so it stands down and says why.
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
						&& call.owner.startsWith("net/minecraftforge/") && "onResourceReload".equals(call.name)) {
					ForbricLog.info("[Forbric/MergedBaseCompat] %s already posts MinecraftForge's reload event itself "
							+ "(%s.%s) — nothing to redirect, and redirecting would post it twice", node.name, call.owner,
							call.desc);
					return false;
				}
			}
		}
		String neo = ForeignType.EVENT_HOOKS.internal(Ecosystem.NEOFORGE);
		List<MethodInsnNode> calls = new java.util.ArrayList<>();
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
						&& neo.equals(call.owner) && "onResourceReload".equals(call.name)
						&& reloadHookShape(call.desc)) {
					calls.add(call);
				}
			}
		}
		if (calls.isEmpty()) return false;
		if (calls.size() != 1) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] ReloadableServerResources calls EventHooks.onResourceReload "
					+ "%d times, not once — not redirecting any of them, because MinecraftForge's reload event would "
					+ "then be posted for some reloads and not others", calls.size());
			return false;
		}
		calls.getFirst().owner = KERNEL_FORGE_RELOAD;
		ForbricLog.info("[Forbric/MergedBaseCompat] ReloadableServerResources now posts both families' reload-listener "
				+ "events (1 call site) — the merged base posted only NeoForge's, so a traditional-Forge mod's "
				+ "AddReloadListenerEvent listeners never ran and its JSON data loaders were never registered");
		return true;
	}

	/**
	 * Gives MinecraftForge's {@code AddReloadListenerEvent.getConditionContext()} a view of the active reload state.
	 *
	 * <p>The carrier compiles it as {@code invokevirtual ReloadableServerResources.getConditionContext()} returning
	 * Forge's {@code ICondition$IContext}; the active reload state belongs to the NeoForge-typed view. The one
	 * invocation is rewritten to {@code invokestatic KernelForgeConditions.contextOf(ReloadableServerResources)} —
	 * the receiver already on the stack becomes the argument, the Forge-typed context comes back, nothing else
	 * moves. This edits a CARRIER class, as {@link #nameTheReloadListenersNeoForgeRefusesToName} does. Exactly one
	 * site expected; idempotent once the kernel owner is present.
	 */
	private static boolean giveMinecraftForgesReloadEventItsConditionContext(ClassNode node) {
		if (!FORGE_RELOAD_EVENT.equals(node.name)) return false;
		List<MethodInsnNode> calls = new java.util.ArrayList<>();
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call)) continue;
				if (KERNEL_FORGE_CONDITIONS.equals(call.owner) && "contextOf".equals(call.name)) return false;
				if (call.getOpcode() == Opcodes.INVOKEVIRTUAL && RELOADABLE_SERVER_RESOURCES.equals(call.owner)
						&& "getConditionContext".equals(call.name) && FORGE_CONDITION_CONTEXT_DESC.equals(call.desc)) {
					calls.add(call);
				}
			}
		}
		if (calls.size() != 1) {
			if (!calls.isEmpty()) {
				ForbricLog.warn("[Forbric/MergedBaseCompat] AddReloadListenerEvent asks for its condition context at "
						+ "%d sites, not one — leaving it alone", calls.size());
			}
			return false;
		}
		MethodInsnNode call = calls.getFirst();
		call.setOpcode(Opcodes.INVOKESTATIC);
		call.owner = KERNEL_FORGE_CONDITIONS;
		call.name = "contextOf";
		call.desc = "(L" + RELOADABLE_SERVER_RESOURCES + ";)L" + FORGE_ICONDITION + "$IContext;";
		call.itf = false;
		ForbricLog.info("[Forbric/MergedBaseCompat] MinecraftForge's AddReloadListenerEvent now gets a condition context "
				+ "adapted from NeoForge's active reload state (1 call site)");
		return true;
	}

	/**
	 * Lets MinecraftForge ingredient types decode through the carrier's own dispatch.
	 *
	 * <p>Merged {@code Ingredient.<clinit>} stores {@code IngredientCodecs.codec(base)} into the single
	 * {@code CODEC} with no Forge dispatch in front of it, so {@code forge:intersection} & co. were a recipe
	 * parsing error. One instruction inserted immediately before that {@code PUTSTATIC}:
	 * {@code KernelForgeIngredients.alsoAskMinecraftForge(Codec)Codec}, which returns
	 * {@code ForgeHooks.ingredientBaseCodec(neo)} — Forge's real {@code either(registry dispatch, base)} with the
	 * NeoForge codec as its base. Raw {@code Codec} in and out, stack unchanged; the shape of
	 * {@link #letFabricResourceConditionsDecide}. Recognised only when the previous real instruction is NeoForge's
	 * factory; already-wrapped stands down (idempotent), anything else stands down and says so. The kill switch
	 * lives in the helper ({@code -Dforbric.forgeIngredients=off}).
	 */
	private static boolean letMinecraftForgeIngredientTypesDecode(ClassNode node) {
		if (!"net/minecraft/world/item/crafting/Ingredient".equals(node.name)) return false;
		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) return false;
		java.util.List<FieldInsnNode> stores = new java.util.ArrayList<>();
		for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC
					&& node.name.equals(field.owner)
					&& ("CODEC".equals(field.name) || "CODEC_NONEMPTY".equals(field.name))
					&& "Lcom/mojang/serialization/Codec;".equals(field.desc)) {
				stores.add(field);
			}
		}
		if (stores.isEmpty()) return false;
		int wrapped = 0, already = 0;
		StringBuilder unrecognised = new StringBuilder();
		for (FieldInsnNode store : stores) {
			AbstractInsnNode previous = store.getPrevious();
			while (previous != null && previous.getOpcode() < 0) previous = previous.getPrevious();
			if (previous instanceof MethodInsnNode done && KERNEL_FORGE_INGREDIENTS.equals(done.owner)) {
				already++;                          // already wrapped: idempotent
				continue;
			}
			if (!(previous instanceof MethodInsnNode factory) || factory.getOpcode() != Opcodes.INVOKESTATIC
					|| !isNeoForgeIngredientCodecFactory(factory)) {
				unrecognised.append(unrecognised.length() == 0 ? "" : ", ").append(store.name)
						.append(" not stored straight from a NeoForge codec factory");
				continue;
			}
			clinit.instructions.insertBefore(store, new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FORGE_INGREDIENTS,
					"alsoAskMinecraftForge", CODEC_TO_CODEC, false));
			wrapped++;
		}
		if (unrecognised.length() > 0) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] Ingredient.%s — leaving it alone rather than wrapping an "
					+ "unrecognised shape", unrecognised);
		}
		if (wrapped == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] Ingredient codec(s) now ask MinecraftForge's ingredient serializers "
				+ "before NeoForge's (%d wrapped, %d already) — forge:intersection/difference/compound/nbt and mod-"
				+ "registered Forge ingredient types were a recipe parsing error on the merged base", wrapped, already);
		return true;
	}

	/** Either line's factory: 26.2's {@code IngredientCodecs.codec(Codec)} or 1.21.1's
	 *  {@code CraftingHelper.makeIngredientCodec(boolean)}. */
	private static boolean isNeoForgeIngredientCodecFactory(MethodInsnNode factory) {
		if (NEO_INGREDIENT_CODECS.equals(factory.owner) && "codec".equals(factory.name)
				&& CODEC_TO_CODEC.equals(factory.desc)) return true;
		return NEO_CRAFTING_HELPER.equals(factory.owner) && "makeIngredientCodec".equals(factory.name)
				&& BOOL_TO_CODEC.equals(factory.desc);
	}

	/**
	 * Lets a MinecraftForge fluid supply its own render model and tint from {@code FluidRenderer.tesselate}.
	 *
	 * <p>Vanilla 26.2's {@code FluidStateModelSet} knows water and lava and answers the missing model for anything
	 * else; genuine Forge's only seam is inside {@code tesselate} — after the model lookup it asks
	 * {@code IClientFluidTypeExtensions.of(fluidState).getModel(...)}, and where the model carries no tint source it
	 * asks {@code getTintColor()} instead of {@code -1}. The merge kept NeoForge's tesselate, with neither ask, so
	 * every Forge modded fluid drew as the missing texture. Two sites, one repair, one flag:
	 * <ul>
	 * <li>A: after the single {@code FluidStateModelSet.get(FluidState)} and its {@code ASTORE n}, insert
	 * {@code ALOAD n; ALOAD 5; ALOAD 1; ALOAD 2; INVOKESTATIC KernelForgeFluids.model; ASTORE n} — stack empty in,
	 * empty out, no label crossed (locals: this=0, level=1, pos=2, output=3, blockState=4, fluidState=5).</li>
	 * <li>B: the {@code IFNULL} after {@code FluidModel.fluidTintSource()} targets {@code ICONST_M1; ISTORE k}; the
	 * constant becomes {@code ALOAD 5; INVOKESTATIC KernelForgeFluids.tintColor} — an int is pushed on both arms,
	 * the label keeps its empty-stack frame.</li>
	 * </ul>
	 * Whole-or-nothing: unless both shapes match exactly once, nothing is edited and the reason is logged.
	 * Idempotent once the kernel owner is named. The flag ({@code -Dforbric.forgeFluidModels=off}) lives in the
	 * helper, which then returns the model by identity and {@code -1}.
	 */
	private static boolean letMinecraftForgeFluidsChooseTheirModel(ClassNode node) {
		if (!FLUID_RENDERER.equals(node.name)) return false;
		MethodNode tesselate = findMethod(node, "tesselate", TESSELATE_DESC);
		if (tesselate == null) return false;

		VarInsnNode modelStore = null;
		InsnNode minusOne = null;
		int lookups = 0, tintArms = 0;
		for (AbstractInsnNode insn = tesselate.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call && KERNEL_FORGE_FLUIDS.equals(call.owner)) return false;
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
					&& "net/minecraft/client/renderer/block/FluidStateModelSet".equals(call.owner)
					&& "get".equals(call.name) && ("(" + FLUID_STATE + ")" + FLUID_MODEL).equals(call.desc)) {
				lookups++;
				if (nextReal(call) instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE) modelStore = store;
			}
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
					&& "net/minecraft/client/renderer/block/FluidModel".equals(call.owner)
					&& "fluidTintSource".equals(call.name)
					&& nextReal(call) instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFNULL) {
				AbstractInsnNode target = jump.label;
				while (target != null && target.getOpcode() < 0) target = target.getNext();
				if (target instanceof InsnNode constant && constant.getOpcode() == Opcodes.ICONST_M1
						&& nextReal(constant) instanceof VarInsnNode store && store.getOpcode() == Opcodes.ISTORE) {
					tintArms++;
					minusOne = constant;
				}
			}
		}
		if (lookups != 1 || modelStore == null || tintArms != 1) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] FluidRenderer.tesselate does not have the expected shape "
					+ "(%d model lookup(s), store %s, %d tint fallback arm(s)) — leaving MinecraftForge fluid models "
					+ "unbridged rather than editing half of it", lookups, modelStore != null, tintArms);
			return false;
		}

		int slot = modelStore.var;
		InsnList funnel = new InsnList();
		funnel.add(new VarInsnNode(Opcodes.ALOAD, slot));
		funnel.add(new VarInsnNode(Opcodes.ALOAD, 5));
		funnel.add(new VarInsnNode(Opcodes.ALOAD, 1));
		funnel.add(new VarInsnNode(Opcodes.ALOAD, 2));
		funnel.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FORGE_FLUIDS, "model", FLUID_MODEL_FUNNEL_DESC, false));
		funnel.add(new VarInsnNode(Opcodes.ASTORE, slot));
		tesselate.instructions.insert(modelStore, funnel);

		InsnList tint = new InsnList();
		tint.add(new VarInsnNode(Opcodes.ALOAD, 5));
		tint.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FORGE_FLUIDS, "tintColor", "(" + FLUID_STATE + ")I", false));
		tesselate.instructions.insert(minusOne, tint);
		tesselate.instructions.remove(minusOne);
		tesselate.maxStack = Math.max(tesselate.maxStack, 4);
		ForbricLog.info("[Forbric/MergedBaseCompat] FluidRenderer.tesselate now asks a MinecraftForge fluid's client "
				+ "extensions for its model and tint — the merge kept NeoForge's tesselate, which never asks, so every "
				+ "Forge modded fluid drew as the missing texture");
		return true;
	}

	/**
	 * Lets a Fabric {@code FluidRenderHandler} supply the sprites and tint the merged {@code tesselate} asks for.
	 *
	 * <p>fabric-rendering-fluids-v1 drives fluid rendering from {@code FluidRendererMixin}, and on this line four of
	 * its five handlers cannot attach at all: it hooks {@code LiquidBlockRenderer.isSameFluid} (declared, never
	 * called), reads {@code waterOverlaySprite} (this base's field is {@code waterOverlay}, written by
	 * {@code setupSprites()} and read by nothing), and redirects {@code BlockState.getBlock()} inside
	 * {@code tesselate} (a call that does not occur in the method). Everything a Fabric mod registers through
	 * {@code FluidRenderHandlerRegistry} was therefore stored where nothing looks. The NeoForge patch this base
	 * carries does ask two things in {@code tesselate}: {@code FluidSpriteCache.getFluidSprites(level, pos, state)}
	 * for the array and {@code IClientFluidTypeExtensions.of(state).getTintColor(state, level, pos)} for the colour,
	 * and both are stack-neutral seams — an array and an int are the only values on the stack at each. Two inserts,
	 * each followed by this method's own parameters (locals 1, 2 and 5: {@code this} is 0, then level, pos, consumer,
	 * blockState, fluidState) and a call into {@code KernelFabricFluids}, which answers NeoForge's value unless a
	 * Fabric handler exists for that fluid. Whole-or-nothing: unless each seam appears exactly once the method is
	 * left untouched and the reason is logged. Idempotent once the kernel owner is named. The kill switch
	 * ({@code -Dforbric.fabricFluids=off}) lives in the helper, which then returns both by identity.
	 */
	private static boolean letFabricFluidsAnswerTheMergedTesselate(ClassNode node) {
		if (!LIQUID_BLOCK_RENDERER.equals(node.name)) return false;
		MethodNode tesselate = findMethod(node, "tesselate", LBR_TESSELATE_DESC);
		if (tesselate == null) return false;
		MethodInsnNode spriteLookup = null, tintLookup = null;
		int spriteLookups = 0, tintLookups = 0;
		for (AbstractInsnNode insn = tesselate.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (KERNEL_FABRIC_FLUIDS.equals(call.owner)) return false;
			if (call.getOpcode() == Opcodes.INVOKESTATIC && NEO_FLUID_SPRITE_CACHE.equals(call.owner)
					&& "getFluidSprites".equals(call.name) && NEO_SPRITES_DESC.equals(call.desc)) {
				spriteLookups++;
				spriteLookup = call;
			}
			if (call.getOpcode() == Opcodes.INVOKEINTERFACE && NEO_FLUID_EXTENSIONS.equals(call.owner)
					&& "getTintColor".equals(call.name) && NEO_TINT_DESC.equals(call.desc)) {
				tintLookups++;
				tintLookup = call;
			}
		}
		if (spriteLookups != 1 || tintLookups != 1) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] LiquidBlockRenderer.tesselate does not have the expected "
					+ "shape (%d sprite lookup(s), %d tint lookup(s)) — leaving Fabric fluid render handlers "
					+ "unbridged rather than editing half of it", spriteLookups, tintLookups);
			return false;
		}

		InsnList sprites = new InsnList();
		sprites.add(new VarInsnNode(Opcodes.ALOAD, 1));
		sprites.add(new VarInsnNode(Opcodes.ALOAD, 2));
		sprites.add(new VarInsnNode(Opcodes.ALOAD, 5));
		sprites.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FABRIC_FLUIDS, "sprites",
				"(" + SPRITE_ARRAY + "Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
						+ FLUID_STATE + ")" + SPRITE_ARRAY, false));
		tesselate.instructions.insert(spriteLookup, sprites);

		InsnList tint = new InsnList();
		tint.add(new VarInsnNode(Opcodes.ALOAD, 1));
		tint.add(new VarInsnNode(Opcodes.ALOAD, 2));
		tint.add(new VarInsnNode(Opcodes.ALOAD, 5));
		tint.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FABRIC_FLUIDS, "tintColor",
				"(ILnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;" + FLUID_STATE + ")I",
				false));
		tesselate.instructions.insert(tintLookup, tint);

		tesselate.maxStack = Math.max(tesselate.maxStack, 5);
		ForbricLog.info("[Forbric/MergedBaseCompat] LiquidBlockRenderer.tesselate now asks a Fabric fluid's "
				+ "FluidRenderHandler for its sprites and tint — this base asks NeoForge's fluid type extensions "
				+ "instead, and the fabric mixin that would have bridged them anchors on calls this base does not "
				+ "make, so every Fabric modded fluid drew with NeoForge's sprites and no tint");
		return true;
	}

	/**
	 * Points fabric-particles-v1's own registry at the {@code register} this base declares.
	 *
	 * <p>Vanilla 1.21.1 keys {@code ParticleEngine.providers} by particle-type id — the base's own untouched copy
	 * ({@code META-INF/forbric/native-reference/FABRIC/.../ParticleEngine.class.bin}) declares
	 * {@code Int2ObjectMap<ParticleProvider<?>> providers} — and both patches replace it with
	 * {@code Map<ResourceLocation, ParticleProvider<?>>}; the FORGE and NEOFORGE copies say so, and the merged base
	 * carries the patched field. Fabric's {@code ParticleManagerAccessor#getFactories()} declares
	 * {@code Int2ObjectMap} because vanilla has one, so on this base it binds to nothing:
	 * {@code InvalidAccessorException: No candidates were found matching providers:Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;}
	 * in {@code net.minecraft.client.particle.ParticleEngine}. Its one caller then stored providers where nothing
	 * reads them, so a Fabric mod registering a particle factory got no particle.
	 *
	 * <p>The caller's body is four instructions of real work: cast the engine to the accessor, ask it for the map,
	 * take the type's numeric id, and put. The patched base has a public {@code register(ParticleType,
	 * ParticleProvider)} that does the same job against the map it actually keeps, so that whole sequence becomes a
	 * call to it. Everything is verified before anything is removed — the accessor call, the {@code Int2ObjectMap.put}
	 * after it, the {@code ParticleEngine} the receiver came from, and the {@code POP} that discards the old put's
	 * answer — and the method is left untouched otherwise. Rewiring the accessor while leaving the put in place would
	 * turn a class that fails to bind into one that throws at runtime.
	 */
	private static boolean letFabricParticleFactoriesReachTheRegisterTheBaseDeclares(ClassNode node) {
		if (!FABRIC_PARTICLE_FACTORIES.equals(node.name)) return false;
		MethodNode register = findMethod(node, "register", PARTICLE_FACTORIES_DESC);
		if (register == null) return false;

		MethodInsnNode factories = null;
		MethodInsnNode put = null;
		for (AbstractInsnNode insn = register.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (PARTICLE_ENGINE.equals(call.owner) && "register".equals(call.name)
					&& PARTICLE_FACTORIES_DESC.equals(call.desc)) {
				return false; // already rewired
			}
			if (call.getOpcode() == Opcodes.INVOKEINTERFACE && PARTICLE_MANAGER_ACCESSOR.equals(call.owner)
					&& "getFactories".equals(call.name)) {
				factories = call;
			}
			if (call.getOpcode() == Opcodes.INVOKEINTERFACE
					&& "it/unimi/dsi/fastutil/ints/Int2ObjectMap".equals(call.owner) && "put".equals(call.name)) {
				put = call;
			}
		}
		if (factories == null || put == null || factories.getNext() == null) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] fabric-particles-v1's particle registry does not have the "
					+ "shape this repair rewires (accessor call %s, Int2ObjectMap.put %s) — leaving it alone rather "
					+ "than editing half of it", factories != null, put != null);
			return false;
		}

		FieldInsnNode engine = null;
		for (AbstractInsnNode back = previousCode(factories); back != null; back = previousCode(back)) {
			// The field is declared by the guest's own class, so the owner is that class and only the
			// descriptor says the map came out of a ParticleEngine.
			if (back instanceof FieldInsnNode field
					&& (PARTICLE_ENGINE.equals(field.owner) || PARTICLE_ENGINE_DESC.equals(field.desc))) {
				engine = field;
				break;
			}
			if (back instanceof VarInsnNode local && local.getOpcode() == Opcodes.ALOAD && local.var == 0) break;
		}
		AbstractInsnNode pop = nextCode(put);
		if (engine == null || pop == null || pop.getOpcode() != Opcodes.POP) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] fabric-particles-v1's particle registry reads its map from "
					+ "somewhere this repair cannot follow (engine field %s, pop after put %s) — leaving it alone",
					engine != null, pop != null && pop.getOpcode() == Opcodes.POP);
			return false;
		}

		for (AbstractInsnNode insn = engine.getNext(); insn != null; ) {
			AbstractInsnNode next = insn.getNext();
			boolean last = insn == pop;
			register.instructions.remove(insn);
			if (last) break;
			insn = next;
		}
		InsnList call = new InsnList();
		call.add(new VarInsnNode(Opcodes.ALOAD, 1));
		call.add(new VarInsnNode(Opcodes.ALOAD, 2));
		call.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, PARTICLE_ENGINE, "register", PARTICLE_FACTORIES_DESC, false));
		register.instructions.insert(engine, call);
		register.maxStack = Math.max(register.maxStack, 3);
		ForbricLog.info("[Forbric/MergedBaseCompat] fabric-particles-v1's ParticleFactoryRegistry now calls this "
				+ "base's ParticleEngine.register(ParticleType, ParticleProvider) instead of storing by particle-type "
				+ "id — both patches key that field by ResourceLocation, so the accessor it used bound to nothing and "
				+ "every Fabric mod's particle factory was written where nothing reads");
		return true;
	}

	/**
	 * Hands the merged custom-payload codec the payload-type provider fabric-networking-api-v1 would have installed.
	 *
	 * <p>Fabric installs it from two mixins that wrap the call building a packet's codec
	 * ({@code CustomPayloadC2SPacketMixin}, {@code CustomPayloadS2CPacketMixin}); both wrap
	 * {@code CustomPacketPayload.codec(FallbackProvider, List)}, which is the shape vanilla and Forge call — the
	 * base's untouched copies under {@code META-INF/forbric/native-reference/{FABRIC,FORGE}} call it, at two sites in
	 * each packet's {@code <clinit>} on the clientbound class and one on the serverbound one. The merged base carries
	 * NeoForge's patch, whose copies call the four-argument
	 * {@code codec(FallbackProvider, List, ConnectionProtocol, PacketFlow)} instead, so those two handlers have no
	 * anchor to attach to and the provider is never installed:
	 * {@code wrapCodec … did not attach (final handler references=0)} three times, and
	 * {@code CustomPayloadC2SPacketMixin applies only partially … missing: @At(INVOKE) …createCodec in
	 * ServerboundCustomPayloadPacket.<clinit>}. The codec they wanted to configure is still reachable: the merge
	 * builds NeoForge's copy of the codec class ({@code CustomPacketPayload$1$forbricneo}), the kernel appends that
	 * copy to the mixin's target list, and Mixin therefore adds fabric's interface, field and setter to it.
	 *
	 * <p>So each four-argument call's answer is passed through {@code KernelFabricPayloads.install}, which calls that
	 * setter with fabric's own decision (play registry for a registry-backed buffer, configuration otherwise, flow of
	 * the enclosing class). Nothing is inserted when a call is already wired, and a class with no four-argument call
	 * is left alone with a warning. The seam is one push of a constant plus one call plus the cast that restores the
	 * stack's exact type, so no branch and no frame is introduced.
	 */
	private static boolean letFabricPayloadTypesReachTheMergedCodec(ClassNode node) {
		boolean serverbound;
		if (SERVERBOUND_CUSTOM_PAYLOAD.equals(node.name)) {
			serverbound = true;
		} else if (CLIENTBOUND_CUSTOM_PAYLOAD.equals(node.name)) {
			serverbound = false;
		} else {
			return false;
		}
		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) return false;

		List<MethodInsnNode> sites = new ArrayList<>();
		for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (KERNEL_FABRIC_PAYLOADS.equals(call.owner)) return false; // already wired
			if (call.getOpcode() == Opcodes.INVOKESTATIC && CUSTOM_PAYLOAD.equals(call.owner)
					&& "codec".equals(call.name) && NEO_CUSTOM_PAYLOAD_CODEC_DESC.equals(call.desc)) {
				sites.add(call);
			}
		}
		if (sites.isEmpty()) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] {} does not call CustomPacketPayload's four-argument codec, so "
					+ "there is nothing to hand fabric's payload registry — leaving the class alone", node.name);
			return false;
		}
		for (MethodInsnNode site : sites) {
			InsnList hook = new InsnList();
			hook.add(new InsnNode(serverbound ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
			hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FABRIC_PAYLOADS, "install",
					"(Ljava/lang/Object;Z)Ljava/lang/Object;", false));
			hook.add(new TypeInsnNode(Opcodes.CHECKCAST, "net/minecraft/network/codec/StreamCodec"));
			clinit.instructions.insert(site, hook);
		}
		clinit.maxStack += 1;
		ForbricLog.info("[Forbric/MergedBaseCompat] %s's custom-payload codec now asks "
				+ "fabric-networking-api-v1's payload registry for the ids vanilla's table does not carry (%d call "
				+ "site(s)) — fabric's two wrappers anchor on the two-argument codec vanilla and Forge call, and this "
				+ "base calls NeoForge's four-argument overload instead", node.name, sites.size());
		return true;
	}

	/** The next instruction that carries code, skipping labels, line numbers and frames. */
	private static AbstractInsnNode nextCode(AbstractInsnNode node) {
		AbstractInsnNode next = node == null ? null : node.getNext();
		while (next != null && next.getOpcode() < 0) next = next.getNext();
		return next;
	}

	/** The previous instruction that carries code, skipping labels, line numbers and frames. */
	private static AbstractInsnNode previousCode(AbstractInsnNode node) {
		AbstractInsnNode before = node == null ? null : node.getPrevious();
		while (before != null && before.getOpcode() < 0) before = before.getPrevious();
		return before;
	}

	/**
	 * Writes {@code WeightedVariants.first} in {@code <init>}, from the local the merged constructor already computes.
	 *
	 * <p>Forge's {@code particleMaterial(ModelData)} reads {@code first} (its only reader in the base) and the merge
	 * dropped the write, so a Forge mod asking a weighted block model for its particle sprite the Forge way NPEs.
	 * Genuine Forge's constructor writes it from the same {@code getFirst()/value()} chain the merged constructor
	 * still computes into local 2; three instructions after that {@code ASTORE 2} restore it. Stands down if
	 * anything already writes the field (rebuilt base) or the chain has a different shape.
	 */
	private static boolean giveMinecraftForgesParticleLookupItsFirstVariant(ClassNode node) {
		if (!WEIGHTED_VARIANTS.equals(node.name)) return false;
		String desc = "L" + BLOCK_STATE_MODEL + ";";
		if (!hasField(node, "first", desc)) return false;
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
						&& WEIGHTED_VARIANTS.equals(field.owner) && "first".equals(field.name)) return false;
			}
		}
		MethodNode init = findMethod(node, "<init>", "(Lnet/minecraft/util/random/WeightedList;)V");
		if (init == null) return false;
		VarInsnNode store = null;
		for (AbstractInsnNode insn = init.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof VarInsnNode var) || var.getOpcode() != Opcodes.ASTORE || var.var != 2) continue;
			// previousReal answers the nearest real instruction AT or before its cursor, so step off each one first.
			AbstractInsnNode a = previousReal(var.getPrevious()), b = a == null ? null : previousReal(a.getPrevious()),
					c = b == null ? null : previousReal(b.getPrevious()), d = c == null ? null : previousReal(c.getPrevious());
			if (a instanceof TypeInsnNode castModel && castModel.getOpcode() == Opcodes.CHECKCAST
					&& BLOCK_STATE_MODEL.equals(castModel.desc)
					&& b instanceof MethodInsnNode value && "net/minecraft/util/random/Weighted".equals(value.owner)
					&& "value".equals(value.name)
					&& c instanceof TypeInsnNode castWeighted && castWeighted.getOpcode() == Opcodes.CHECKCAST
					&& "net/minecraft/util/random/Weighted".equals(castWeighted.desc)
					&& d instanceof MethodInsnNode first && "getFirst".equals(first.name)) {
				store = var;
				break;
			}
		}
		if (store == null) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] WeightedVariants.<init> no longer computes the first model into "
					+ "local 2 the way the merge left it — not writing 'first'");
			return false;
		}
		InsnList write = new InsnList();
		write.add(new VarInsnNode(Opcodes.ALOAD, 0));
		write.add(new VarInsnNode(Opcodes.ALOAD, 2));
		write.add(new FieldInsnNode(Opcodes.PUTFIELD, WEIGHTED_VARIANTS, "first", desc));
		init.instructions.insert(store, write);
		init.maxStack = Math.max(init.maxStack, 2);
		ForbricLog.warn("[Forbric/MergedBaseCompat] WeightedVariants.first is written again (1 field, in <init>) — "
				+ "Forge's particleMaterial(ModelData) is its only reader and the merge dropped genuine Forge's write");
		return true;
	}

	private static boolean addMissingForgeFluidTypeBridge(ClassNode node) {
		if ((node.access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) != 0) return false;
		if (!node.name.startsWith("net/minecraft/world/level/material/")) return false;
		if (!node.interfaces.contains("net/neoforged/neoforge/common/extensions/IFluidExtension")) return false;
		if (hasMethod(node, "getFluidType", "()Lnet/minecraftforge/fluids/FluidType;")) return false;

		MethodNode bridge = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
				"getFluidType", "()Lnet/minecraftforge/fluids/FluidType;", null, null);
		bridge.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		bridge.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
				"net/forbric/kernel/interop/ForgeRuntimeInterop",
				"forgeFluidType", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
		bridge.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, "net/minecraftforge/fluids/FluidType"));
		bridge.instructions.add(new InsnNode(Opcodes.ARETURN));
		bridge.maxStack = 1;
		bridge.maxLocals = 1;
		node.methods.add(bridge);
		ForbricLog.warn("[Forbric/MergedBaseCompat] added Forge FluidType bridge to %s",
				node.name.replace('/', '.'));
		return true;
	}

	private static boolean addMissingForgeKeyMappingLookupInitializer(ClassNode node) {
		if (!"net/minecraft/client/KeyMapping".equals(node.name)) return false;
		String forgeLookup = "Lnet/minecraftforge/client/settings/KeyMappingLookup;";
		if (!hasField(node, "MAP", forgeLookup) || initializesStaticField(node, "MAP", forgeLookup)) return false;

		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) {
			clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
			clinit.instructions.add(new InsnNode(Opcodes.RETURN));
			clinit.maxLocals = 0;
			node.methods.add(clinit);
		}

		boolean inserted = false;
		for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.RETURN) continue;
			clinit.instructions.insertBefore(insn, new TypeInsnNode(Opcodes.NEW,
					ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.FORGE)));
			clinit.instructions.insertBefore(insn, new InsnNode(Opcodes.DUP));
			clinit.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESPECIAL,
					ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.FORGE), "<init>", "()V", false));
			clinit.instructions.insertBefore(insn, new FieldInsnNode(Opcodes.PUTSTATIC,
					"net/minecraft/client/KeyMapping", "MAP", forgeLookup));
			inserted = true;
		}
		if (!inserted) return false;

		clinit.maxStack = Math.max(clinit.maxStack, 2);
		ForbricLog.warn("[Forbric/MergedBaseCompat] initialized Forge KeyMapping lookup on merged client base");
		return true;
	}

	/**
	 * Points {@code KeyMapping.click} at the key lookup that registration actually populates.
	 *
	 * <p>The byte-merge left {@code KeyMapping} with TWO static fields both named {@code MAP} — NeoForge's
	 * {@code KeyMappingLookup} and MinecraftForge's (same name, different descriptor: legal in bytecode, unwritable
	 * in Java source). Every WRITE goes to the NeoForge one ({@code registerMapping}, the constructors,
	 * {@code setKeyModifierAndCode}, {@code resetMapping}), and {@code <clinit>} only ever assigned that one. The
	 * merge also kept BOTH {@code forAllKeyMappings} overloads, and they READ different maps: the 3-arg one — used
	 * by {@code KeyMapping.set}, which drives {@code isDown} — reads NeoForge's, while the 2-arg one, whose single
	 * caller is {@code KeyMapping.click} (it drives {@code clickCount}), reads MinecraftForge's.
	 *
	 * <p>So the Forge lookup is permanently EMPTY and {@code click} matches nothing: {@code clickCount} never
	 * increments and {@code consumeClick()} is forever false. That kills every {@code consumeClick}-driven key for
	 * vanilla AND every mod — inventory (E), chat (T), command ({@code /}), drop (Q) — while {@code isDown} keys
	 * (WASD, sneak, attack) keep working, because {@code set} reads the populated map. ESC still opens the pause
	 * menu, because that is a direct key-code check in {@code KeyboardHandler}, not a {@code KeyMapping} — which is
	 * exactly the "ESC pauses but E does nothing" shape this presents as.
	 *
	 * <p>Both {@code getAll(InputConstants$Key)} overloads return {@code List<KeyMapping>}, so redirecting the field
	 * read and the call is descriptor-identical. {@link #addMissingForgeKeyMappingLookupInitializer} still runs, so
	 * the Forge lookup stays non-null for any Forge code that reaches for it directly.
	 */
	private static boolean routeKeyMappingClickToPopulatedLookup(ClassNode node) {
		if (!"net/minecraft/client/KeyMapping".equals(node.name)) return false;

		String forgeLookup = "Lnet/minecraftforge/client/settings/KeyMappingLookup;";
		String neoLookup = "Lnet/neoforged/neoforge/client/settings/KeyMappingLookup;";
		// Only meaningful when the merge actually produced BOTH lookups; a single-ecosystem base is already coherent.
		if (!hasField(node, "MAP", forgeLookup) || !hasField(node, "MAP", neoLookup)) return false;

		boolean changed = false;
		for (MethodNode lookup : node.methods) {
			if ("<init>".equals(lookup.name) || "<clinit>".equals(lookup.name)) continue;
		for (AbstractInsnNode insn = lookup.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.GETSTATIC && insn instanceof FieldInsnNode field
					&& "MAP".equals(field.name) && forgeLookup.equals(field.desc)) {
				field.desc = neoLookup;
				changed = true;
			} else if (insn instanceof MethodInsnNode call
					&& ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.FORGE).equals(call.owner)
					&& "getAll".equals(call.name)) {
				call.owner = ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.NEOFORGE);
				changed = true;
			}
		}
		}
		if (!changed) return false;

		ForbricLog.warn("[Forbric/MergedBaseCompat] routed KeyMapping.click to the populated (NeoForge) key lookup "
				+ "— the merge left it reading the Forge-side MAP, which is never written, so every consumeClick key "
				+ "(inventory/chat/command/drop) was dead");
		return true;
	}

	/**
	 * Gives {@code ParticleResources}' vanilla-typed {@code providers} field a live view of the one that is written.
	 *
	 * <p>The same failure class as {@link #routeKeyMappingClickToPopulatedLookup}, at field level. Vanilla declares
	 * {@code providers} as {@code Int2ObjectMap} keyed by particle id; NeoForge 26.2.0.88 RE-TYPES that field to
	 * {@code Map<Identifier, ?>}. Same name, different descriptor is legal, so the merge keeps both and the
	 * surviving {@code <init>} writes only NeoForge's. The vanilla-typed one is null for the life of the process.
	 *
	 * <p>The merge tool sees this pair and correctly declines to delete either — deleting the unwritten one trades
	 * an NPE for a {@code NoSuchFieldError} at the same instruction — and it cannot repair it: its
	 * exclusive-added-field initializer is scoped to fields an ecosystem ADDED, and this is a RE-TYPED VANILLA
	 * field, outside that set by construction. So the repair belongs here, where the whole class is in hand.
	 *
	 * <p>A view rather than a second map, because the two halves have to stay ONE mechanism. fabric-api's
	 * {@code DirectParticleProviderRegistry.register} reads the field DIRECTLY — {@code getfield providers} of the
	 * {@code Int2ObjectMap} descriptor, then {@code PARTICLE_TYPE.getId(type)}, then {@code put(int, provider)} —
	 * so rewriting accessors cannot reach it, and an empty map of its own would swallow the registration and leave
	 * the particle silently unrendered. Writes through the int-keyed face have to be visible to
	 * {@code ParticleEngine.makeParticle}, which reads the {@code Identifier}-keyed one.
	 *
	 * <p>The insert goes immediately after {@code <init>}'s write of the live map and BEFORE its
	 * {@code registerProviders()} call, not before {@code RETURN}: fabric-api's {@code ParticleResourcesMixin}
	 * injects at {@code registerProviders}'s RETURN, so a repair placed at the end of the constructor is still too
	 * late and reproduces the crash while looking correct.
	 *
	 * <p>It also repoints {@code getProvider} at the live map. MinecraftForge added {@code providersByName} and
	 * filled it from its own {@code register}, which the merge dropped — so the merged class initializes it, from
	 * a synthetic default AFTER {@code registerProviders} has already run, and nothing ever puts anything in it.
	 * The two maps held the same thing by construction (both keyed {@code getKey(type)}, same descriptor), so this
	 * is a rename.
	 */
	private static boolean giveTheVanillaParticleMapAViewOfTheLiveOne(ClassNode node) {
		if (!PARTICLE_RESOURCES.equals(node.name)) return false;
		// Only when the merge actually split it. A single-ecosystem or rebuilt base is already coherent.
		if (!hasField(node, "providers", NAME_KEYED) || !hasField(node, "providers", ID_KEYED)) return false;

		MethodNode init = findMethod(node, "<init>", "()V");
		if (init == null) return false;

		FieldInsnNode anchor = null;
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.PUTFIELD
						|| !node.name.equals(field.owner) || !"providers".equals(field.name)) {
					continue;
				}
				if (ID_KEYED.equals(field.desc)) {
					// Already written by something — a rebuilt base, or this pass having run before. Stand down:
					// this is also what makes the pass idempotent.
					return false;
				}
				if (!NAME_KEYED.equals(field.desc)) continue;
				if (anchor != null || method != init) {
					ForbricLog.warn("[Forbric/MergedBaseCompat] ParticleResources writes its provider map more than "
							+ "once, or outside <init> — the view below would capture a map that is later replaced, "
							+ "so it is not installed");
					return false;
				}
				anchor = field;
			}
		}
		if (anchor == null) return false;

		InsnList view = new InsnList();
		view.add(new VarInsnNode(Opcodes.ALOAD, 0));
		view.add(new VarInsnNode(Opcodes.ALOAD, 0));
		view.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "providers", NAME_KEYED));
		view.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_PARTICLES, "intKeyedView",
				"(Ljava/util/Map;)Ljava/lang/Object;", false));
		view.add(new TypeInsnNode(Opcodes.CHECKCAST, ID_KEYED.substring(1, ID_KEYED.length() - 1)));
		view.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, "providers", ID_KEYED));
		init.instructions.insert(anchor, view);
		init.maxStack = Math.max(init.maxStack, 2);

		routeGetProviderAtTheLiveMap(node);

		ForbricLog.warn("[Forbric/MergedBaseCompat] ParticleResources had two `providers` fields and only one was "
				+ "ever written — the vanilla-typed one, which fabric-api's particle registry reads directly, was "
				+ "null, so any mod using that API crashed inside Minecraft.<init>. It is now a live view of the "
				+ "map that IS written");
		return true;
	}

	/**
	 * Stops one ecosystem's condition dialect from failing the other ecosystem's data files — and with them the
	 * whole registry load.
	 *
	 * <p>The merged {@code RegistryLoadTask$PendingRegistration.loadFromResource} carries NeoForge's patch: stock
	 * Minecraft's body calls {@code Decoder.parse} straight, and the merged one wraps every element in
	 * {@code ConditionalOps.createConditionalCodec} first. There is no switch on it and no per-pack scoping, so
	 * EVERY datapack-registry element from EVERY pack is judged by NeoForge's evaluator.
	 *
	 * <p>A multi-loader mod ships one data tree carrying BOTH dialects — {@code "fabric:load_conditions"} and
	 * {@code "neoforge:conditions"} in the same file — which is what Architectury emits. Its Fabric build
	 * registers the condition type on the Fabric side only, so the NeoForge dispatch cannot resolve the id and
	 * {@code RegistryDataLoader} escalates that into "Failed to load registries due to errors". The server does
	 * not start and the world does not open: a fatal, produced by ordinary mod output.
	 *
	 * <p>{@code ICondition.CODEC} is a registry dispatch built in one static initializer and reused everywhere,
	 * including by {@code LIST_CODEC} two instructions later, so ONE insertion covers datapack registries,
	 * recipes, loot tables and advancements alike. The kernel's wrapper decodes an unknown type as a condition
	 * that does not veto, leaving the judgement to the ecosystem that owns the id.
	 *
	 * <p>Inserted rather than replaced, and stack-neutral: a {@code Codec} goes in and a {@code Codec} comes out,
	 * so the existing {@code PUTSTATIC} is untouched and there is no frame to recompute.
	 */
	private static boolean letForeignResourceConditionsThrough(ClassNode node) {
		if (!ICONDITION.equals(node.name)) return false;
		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) return false;

		FieldInsnNode target = null;
		for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC
					&& ICONDITION.equals(field.owner) && "CODEC".equals(field.name)
					&& CODEC_DESC.equals(field.desc)) {
				if (target != null) {
					ForbricLog.warn("[Forbric/MergedBaseCompat] ICondition.CODEC is assigned more than once — not "
							+ "wrapping it, because only one of the assignments would be the one that survives");
					return false;
				}
				target = field;
			}
		}
		if (target == null) return false;
		if (target.getPrevious() instanceof MethodInsnNode already
				&& KERNEL_NEO_CONDITIONS.equals(already.owner)) {
			return false;                       // already wrapped: idempotent
		}

		clinit.instructions.insertBefore(target, new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_NEO_CONDITIONS,
				"lenient", "(" + CODEC_DESC + ")" + CODEC_DESC, false));
		ForbricLog.info("[Forbric/MergedBaseCompat] NeoForge's resource-condition codec now tolerates a condition "
				+ "type it does not own — the merged base runs that evaluator over EVERY datapack element from "
				+ "every pack, so a Fabric mod's own condition used to fail the whole registry load and the world "
				+ "with it");
		return true;
	}

	/**
	 * The same wrap on MinecraftForge's {@code ICondition.CODEC} — the THIRD strict evaluator, and the one that
	 * had not been hit yet.
	 *
	 * <p>The merged {@code ResourceManagerRegistryLoadTask.load} calls
	 * {@code ConditionCodec.wrap} at offset 15 while its own {@code lambda$load$1} builds NeoForge's
	 * {@code ConditionalOps}: both ecosystems' evaluators are live in the same method, over every datapack
	 * registry element. {@code LootPool} names the MinecraftForge one too. So a mod whose condition type only
	 * MinecraftForge cannot resolve fails a world load exactly the way waystones did on the NeoForge side.
	 *
	 * <p>Not {@code SAFE_CODEC}, which MinecraftForge already ships and which looks like the answer:
	 * {@code <clinit>} offsets 24-35 show it is {@code CODEC.orElse(FalseCondition.INSTANCE)}, so an unparseable
	 * condition evaluates FALSE and the element is dropped. Silently missing content is worse than the crash.
	 */
	/**
	 * Converts a guest mixin's private "skip this file" sentinel before the merged reader casts it and dies.
	 *
	 * <p>fabric-api's {@code SimpleJsonResourceReloadListenerMixin} is a producer and a consumer that only work
	 * as a pair, and on the merged base exactly one of them applies. The producer — a {@code @WrapOperation} on
	 * {@code Codec.parse} — returns {@code DataResult.success(SKIP_DATA_MARKER)}, a bare {@code new Object()},
	 * when a file's conditions say no. The consumer, an {@code @Inject} that recognises the marker, targets
	 * {@code lambda$scanDirectory$0(Codec,Identifier,Map,Object)}; the merge left the class carrying TWO methods
	 * of that name and the live {@code invokedynamic} binds the OTHER one,
	 * {@code (Identifier,Identifier,Map,Optional)}. So the marker reaches {@code DataResult.ifSuccess}, whose
	 * consumer casts it to {@code Optional}, and the datapack load dies: "can't proceed with server load".
	 *
	 * <p>Both {@code scanDirectory} and {@code scanDirectoryWithModifier} are repaired, not just the one observed
	 * failing. They are the same shape with the same consumer contract, the second is the one recipes use, and
	 * this file already carries the lesson about patching a call site instead of the funnel and silently missing
	 * every recipe.
	 *
	 * <p>The {@code ifSuccess} CALL is replaced rather than its receiver wrapped, and that is not a style
	 * choice. The {@code invokedynamic} that builds the consumer pops three captured values first, so the
	 * {@code DataResult} is buried under them and is never on top of the stack at any instruction boundary
	 * before the call — an insertion there operates on the captured Map instead, which is an
	 * {@code IncompatibleClassChangeError} at the first datapack. An {@code invokestatic} of the same
	 * {@code (DataResult, Consumer) -> DataResult} shape moves nothing.
	 *
	 * <p>Idempotent by construction: the second pass finds no {@code ifSuccess} left to replace.
	 */
	private static boolean translateAGuestsPrivateSkipMarker(ClassNode node) {
		if (!JSON_RELOAD_LISTENER.equals(node.name)) return false;

		int repaired = 0;
		for (MethodNode method : node.methods) {
			if (!"scanDirectory".equals(method.name) && !"scanDirectoryWithModifier".equals(method.name)) continue;
			if (method.instructions == null) continue;

			AbstractInsnNode call = null;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode m && "ifSuccess".equals(m.name)
						&& "com/mojang/serialization/DataResult".equals(m.owner)) {
					if (call != null) {
						ForbricLog.warn("[Forbric/MergedBaseCompat] %s.%s has more than one DataResult.ifSuccess — "
								+ "not repairing it, because which one receives the guest's skip marker is no "
								+ "longer decidable from the shape", node.name, method.name);
						call = null;
						break;
					}
					call = insn;
				}
			}
			if (call == null) continue;

			method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FABRIC_CONDITIONS,
					"ifSuccessWithoutAForeignSkipMarker",
					"(" + DATA_RESULT + "Ljava/util/function/Consumer;)" + DATA_RESULT, false));
			repaired++;
		}
		if (repaired == 0) return false;

		ForbricLog.info("[Forbric/MergedBaseCompat] a guest mixin's private skip marker is now translated before "
				+ "%s casts it (%d reader(s) repaired) — fabric-api's condition mixin applies only half here, and "
				+ "the half that runs produces a bare Object where the half that does not would have removed the "
				+ "file. Unrepaired, one condition-gated data file whose condition is false stops the server "
				+ "starting at all", node.name, repaired);
		return true;
	}

	private static boolean letForeignResourceConditionsThroughMinecraftForge(ClassNode node) {
		if (!FORGE_ICONDITION.equals(node.name)) return false;
		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) return false;

		FieldInsnNode target = null;
		for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC
					&& FORGE_ICONDITION.equals(field.owner) && "CODEC".equals(field.name)
					&& CODEC_DESC.equals(field.desc)) {
				if (target != null) {
					ForbricLog.warn("[Forbric/MergedBaseCompat] MinecraftForge's ICondition.CODEC is assigned more "
							+ "than once — not wrapping it, because only one of the assignments would survive");
					return false;
				}
				target = field;
			}
		}
		if (target == null) return false;
		if (target.getPrevious() instanceof MethodInsnNode already
				&& KERNEL_FORGE_CONDITIONS.equals(already.owner)) {
			return false;                       // already wrapped: idempotent
		}

		clinit.instructions.insertBefore(target, new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FORGE_CONDITIONS,
				"lenient", "(" + CODEC_DESC + ")" + CODEC_DESC, false));
		ForbricLog.info("[Forbric/MergedBaseCompat] MinecraftForge's resource-condition codec now tolerates a "
				+ "condition type it does not own — the merged base runs that evaluator over every datapack "
				+ "registry element AND every loot pool, so another ecosystem's condition used to fail the whole "
				+ "registry load and the world with it. OPTIONAL_FEILD_CODEC and SAFE_CODEC derive from CODEC "
				+ "later in the same <clinit>, so all three readers inherit this");
		return true;
	}

	/**
	 * Makes {@code DefaultAttributes} read BOTH ecosystems' mod-attribute maps, not just the one that won the merge.
	 *
	 * <p>Both families collect a mod's entity attributes into a map of their own —
	 * {@code ForgeHooks.FORGE_ATTRIBUTES} and NeoForge's {@code CommonHooks} equivalent — and vanilla's
	 * {@code DefaultAttributes} is the single consumer both patch. The merge keeps one patch, and it kept
	 * NeoForge's: {@code javap} of the merged class shows {@code getSupplier} and {@code hasSupplier} each calling
	 * {@code CommonHooks.getAttributesView()}, and a constant-pool scan of the whole merged base finds
	 * {@code EntityAttributeCreationEvent} named nowhere.
	 *
	 * <p>So a traditional MinecraftForge mod's attributes went into a map with no reader — the producer/consumer
	 * split this project has hit at field level before, here at method level. An {@code AttributeSupplier} is what
	 * gives a living entity its health and movement and an entity without one is refused, so it is not a
	 * degradation: {@code cursed_breeding} logged "has no attributes" 348 times in one boot and its mobs could not
	 * exist.
	 *
	 * <p>Both call sites take no arguments and return {@code Map}, so each is an owner/name replacement on one
	 * instruction with nothing on the stack moved.
	 */
	private static boolean serveDefaultAttributesBothEcosystems(ClassNode node) {
		if (!DEFAULT_ATTRIBUTES.equals(node.name)) return false;
		int redirected = 0;
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
						|| !NEO_COMMON_HOOKS.equals(call.owner) || !"getAttributesView".equals(call.name)
						|| !ATTRIBUTES_VIEW.equals(call.desc)) {
					continue;
				}
				call.owner = KERNEL_FORGE_ATTRIBUTES;
				call.name = "attributesView";
				redirected++;
			}
		}
		if (redirected == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] DefaultAttributes now reads both ecosystems' mod-attribute maps "
				+ "(%d call site(s)) — the merge kept only NeoForge's reader, so a traditional MinecraftForge mod's "
				+ "entities had no attributes and could not exist", redirected);
		return true;
	}

	static boolean restoreForgeClientInit(ClassNode node) {
		if (!"net/minecraft/client/Minecraft".equals(node.name)
				|| "off".equalsIgnoreCase(System.getProperty("forbric.forgeClientInit", "on"))) return false;
		String owner = ForeignType.CLIENT_HOOKS.internal(Ecosystem.NEOFORGE);
		String target = "net/forbric/kernel/runtime/KernelForgeClientInit";
		String init = "(Lnet/minecraft/client/Minecraft;Lnet/minecraft/server/packs/resources/ReloadableResourceManager;)V";
		// Line-specific: 1.21.1 calls onRegisterParticleProviders(ParticleEngine), 26.2 calls it with
		// ParticleResources. Accepting only one regressed the other line, so both are allowed.
		String particlesEngine = "(Lnet/minecraft/client/particle/ParticleEngine;)V";
		String particlesResources = "(Lnet/minecraft/client/particle/ParticleResources;)V";
		List<MethodInsnNode> matches = new java.util.ArrayList<>();
		MethodNode constructor = null;
		int initializers = 0, providers = 0;
		for (MethodNode method : node.methods) {
			if (!"<init>".equals(method.name)) continue;
			for (AbstractInsnNode instruction : method.instructions) {
				if (!(instruction instanceof MethodInsnNode call)) continue;
				if (!"initClientHooks".equals(call.name) && !"onRegisterParticleProviders".equals(call.name)) continue;
				if (target.equals(call.owner)) return false;
				if (!owner.equals(call.owner)) continue;
				if (call.getOpcode() != Opcodes.INVOKESTATIC || call.itf) return false;
				if ("initClientHooks".equals(call.name) && init.equals(call.desc)) initializers++;
				else if ("onRegisterParticleProviders".equals(call.name)
						&& (particlesEngine.equals(call.desc) || particlesResources.equals(call.desc))) providers++;
				else return false;
				if (constructor != null && constructor != method) return false;
				constructor = method;
				matches.add(call);
			}
		}
		if (initializers != 1 || providers != 1) return false;
		for (MethodInsnNode call : matches) call.owner = target;
		// Both sites land or neither does (the checks above are whole-or-nothing), so both bridges are recorded
		// here; EventBridges.verify(CLIENT_INIT) names them at the client setup hook if this repair stood down.
		EventBridges.installed(GameEventBridge.CLIENT_INIT_HOOKS);
		EventBridges.installed(GameEventBridge.PARTICLE_PROVIDERS);
		ForbricLog.info("[Forbric/MergedBaseCompat] Minecraft now initializes both Forge families' client hooks and particles");
		return true;
	}

	static boolean restoreForgeGeometryReload(ClassNode node) {
		if (!"net/minecraft/client/resources/model/ModelManager".equals(node.name)
				|| "off".equalsIgnoreCase(System.getProperty("forbric.forgeClientInit", "on"))) return false;
		String desc = "(Lnet/minecraft/server/packs/resources/PreparableReloadListener$SharedState;Ljava/util/concurrent/Executor;"
				+ "Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;";
		MethodNode method = findMethod(node, "reload", desc);
		// Before the SharedState shape Minecraft passed the manager itself, and ModelManager is still that shape on
		// 1.21.1: (PreparationBarrier, ResourceManager, ProfilerFiller, ProfilerFiller, Executor, Executor). Slot 1
		// is then the barrier rather than the SharedState, which is why the entry proof below only applies to the
		// newer one; the older one is identified by its own descriptor.
		boolean legacy = false;
		if (method == null) {
			method = findMethod(node, "reload", LEGACY_RELOAD_DESC);
			legacy = method != null;
		}
		if (method == null || (method.access & Opcodes.ACC_STATIC) != 0) return false;
		for (AbstractInsnNode instruction : method.instructions) {
			if (instruction instanceof MethodInsnNode call
					&& (("net/forbric/kernel/runtime/KernelForgeClientInit".equals(call.owner)
							&& "initGeometryLoaders".equals(call.name))
						|| ("net/minecraftforge/client/model/geometry/GeometryLoaderManager".equals(call.owner)
							&& "init".equals(call.name)))) return false;
		}
		AbstractInsnNode first = method.instructions.getFirst();
		while (first != null && first.getOpcode() < 0) first = first.getNext();
		if (!legacy) {
			if (!(first instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD || load.var != 1) return false;
			AbstractInsnNode next = first.getNext();
			while (next != null && next.getOpcode() < 0) next = next.getNext();
			if (!(next instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEVIRTUAL
					|| !"net/minecraft/server/packs/resources/PreparableReloadListener$SharedState".equals(call.owner)
					|| !"resourceManager".equals(call.name)
					|| !"()Lnet/minecraft/server/packs/resources/ResourceManager;".equals(call.desc)) return false;
		}
		method.instructions.insertBefore(first, new MethodInsnNode(Opcodes.INVOKESTATIC,
				"net/forbric/kernel/runtime/KernelForgeClientInit", "initGeometryLoaders", "()V", false));
		ForbricLog.info("[Forbric/MergedBaseCompat] ModelManager initializes Forge geometry loaders on every resource reload");
		return true;
	}

	/**
	 * The pre-{@code SharedState} reload signature, which 1.21.1's {@code ModelManager} still implements: the
	 * resource manager travels as its own parameter instead of through {@code PreparableReloadListener.SharedState}.
	 */
	private static final String LEGACY_RELOAD_DESC =
			"(Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;"
			+ "Lnet/minecraft/server/packs/resources/ResourceManager;"
			+ "Lnet/minecraft/util/profiling/ProfilerFiller;Lnet/minecraft/util/profiling/ProfilerFiller;"
			+ "Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)"
			+ "Ljava/util/concurrent/CompletableFuture;";

	/**
	 * Lets a Fabric mod add a client reload listener the way Fabric mods always have, without killing the client.
	 *
	 * <p>{@code AddClientReloadListenersEvent.lookupName} names each listener already in the resource manager by
	 * asking {@code VanillaClientListeners.getNameForClass}, and when that returns null it THROWS: "A non-vanilla
	 * reload listener … was added via mixin before the AddClientReloadListenerEvent!". The assertion is written
	 * for an instance whose only mods are NeoForge mods. Adding a listener by mixin is ordinary Fabric practice —
	 * there is no event for it to go through — so on a tri-ecosystem instance it fires on CORRECT mod code, from
	 * inside {@code ClientHooks.initClientHooks}, which runs inside {@code Minecraft.<init>}: vistas took the whole
	 * client down before it drew a frame.
	 *
	 * <p>The name is a sort key and a registry key and nothing else, so a synthesised one leaves the listener
	 * registered, sorted and RUNNING — which is the difference between this and swallowing the exception. Only
	 * the lookup inside this event is redirected: NeoForge's own {@code ClientNeoForgeMod} asks the same method
	 * about its own listeners, and those are in the table.
	 *
	 * <p>One instruction: same opcode, same descriptor, same stack.
	 */
	private static boolean nameTheReloadListenersNeoForgeRefusesToName(ClassNode node) {
		if (!ADD_CLIENT_RELOAD_LISTENERS.equals(node.name)) return false;
		int redirected = 0;
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
						|| !VANILLA_CLIENT_LISTENERS.equals(call.owner)
						|| !"getNameForClass".equals(call.name) || !NAME_FOR_CLASS.equals(call.desc)) {
					continue;
				}
				call.owner = KERNEL_RELOAD_NAMES;
				call.name = "nameFor";
				redirected++;
			}
		}
		if (redirected == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] a client reload listener NeoForge cannot name is now given one "
				+ "(%d lookup(s) redirected) — it used to throw inside Minecraft.<init> over a Fabric mod adding a "
				+ "listener by mixin, which is how Fabric mods have always added them", redirected);
		return true;
	}

	/**
	 * Gives {@code fabric:load_conditions} an evaluator again, at the one place every consumer funnels through.
	 *
	 * <p>The other half of {@link #letForeignResourceConditionsThrough}. That one stopped NeoForge's evaluator
	 * failing a whole world load over an id it does not own; this one makes the answer come from the mod that
	 * does own it. fabric-api reads that key from exactly two mixins and the merged base defeats both — one
	 * anchors at a {@code Decoder.parse} NeoForge's patch replaced with {@code Codec.parse}, the other targets a
	 * lambda whose descriptor the same patch changed — and the kernel's own {@code defaultRequire} rewrite turns
	 * the first into a SILENT soft-skip. So every Fabric mod's conditional data file has loaded unconditionally
	 * here, and a config toggle meant to gate content did nothing.
	 *
	 * <p>{@code ConditionalOps} has four public factories and all four funnel into
	 * {@code createConditionalCodecWithConditions(Codec, String)}, so wrapping that one covers the datapack
	 * registries, recipes, loot tables and advancements together. A per-call-site patch would have missed
	 * recipes, which reach it through {@code scanDirectoryWithModifier} rather than {@code scanDirectory}.
	 *
	 * <p>Inserted immediately before the method's single {@code ARETURN}, where the finished {@code Codec} is
	 * already the only thing on the stack: a {@code Codec} goes in and a {@code Codec} comes out, so nothing
	 * moves and there is no frame to recompute. More than one {@code ARETURN} means the method is not the shape
	 * this reasoning was checked against, and the pass stands down whole rather than wrapping one exit.
	 */
	private static boolean letFabricResourceConditionsDecide(ClassNode node) {
		if (!CONDITIONAL_OPS.equals(node.name)) return false;
		MethodNode factory = findMethod(node, "createConditionalCodecWithConditions", CONDITIONAL_FACTORY);
		if (factory == null) return false;

		AbstractInsnNode exit = null;
		for (AbstractInsnNode insn = factory.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.ARETURN) continue;
			if (exit != null) {
				ForbricLog.warn("[Forbric/MergedBaseCompat] ConditionalOps' codec factory has more than one exit — "
						+ "not wrapping it, because wrapping one of them would judge some data files and not "
						+ "others with no way to tell which");
				return false;
			}
			exit = insn;
		}
		if (exit == null) return false;
		if (exit.getPrevious() instanceof MethodInsnNode already
				&& KERNEL_FABRIC_CONDITIONS.equals(already.owner)) {
			return false;                       // already wrapped: idempotent
		}

		factory.instructions.insertBefore(exit, new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_FABRIC_CONDITIONS,
				"alsoAskFabric", "(Lcom/mojang/serialization/Codec;)Lcom/mojang/serialization/Codec;", false));

		int funnelled = 0;
		for (MethodNode method : node.methods) {
			if (method == factory) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode call && CONDITIONAL_OPS.equals(call.owner)
						&& call.name.startsWith("createConditionalCodec")) {
					funnelled++;
					break;
				}
			}
		}
		ForbricLog.info("[Forbric/MergedBaseCompat] fabric:load_conditions has an evaluator again: ConditionalOps' "
				+ "one codec factory is wrapped and %d other public entry point(s) funnel through it — datapack "
				+ "registries, recipes, loot tables and advancements all decode through it. fabric-api's own two "
				+ "mixins for this cannot apply on the merged base", funnelled);
		return true;
	}

	/**
	 * Lets monster rooms generate again, by giving the NeoForge data map a vanilla fallback.
	 *
	 * <p>The merged {@code MonsterRoomFeature.randomEntityId} is two instructions:
	 * {@code invokestatic MonsterRoomHooks.getRandomMonsterRoomMob}. That reads a static {@code WeightedList} which
	 * only a {@code DataMapsUpdatedEvent} listener fills, and nothing in a Forbric instance had ever loaded a data
	 * map — a constant-pool scan of the whole merged base finds {@code DataMapLoader} named by nothing at all,
	 * because the merge kept MinecraftForge's {@code ReloadableServerResources}. So the list was null and the
	 * feature threw.
	 *
	 * <p>The kernel's previous answer was a {@code MethodBodyNeuter} on {@code MonsterRoomFeature.place}, which
	 * does not fail — it means no dungeon, and therefore no spawner and no dungeon chest, in EVERY world every
	 * player generates, with or without mods. A whole piece of vanilla, switched off silently, for everyone.
	 *
	 * <p>{@link net.forbric.kernel.runtime.KernelNeoWorldgen} now loads the data maps for real, so the primary
	 * path works and a NeoForge mod's additions count. This redirect is what makes that recoverable rather than
	 * load-bearing: when the data map is missing anyway, dungeons still generate from vanilla's own set. The two
	 * sets are the same distribution — vanilla's {@code MOBS} array is {@code {SKELETON, ZOMBIE, ZOMBIE, SPIDER}}
	 * and NeoForge's shipped data map is skeleton 100 / spider 100 / zombie 200 — so the fallback is vanilla's
	 * behaviour and not an approximation of it.
	 *
	 * <p>One instruction for one: the call is static, takes the same argument and returns the same type, so
	 * nothing on the stack or in a frame moves.
	 */
	private static boolean letDungeonsGenerateWithoutTheDataMap(ClassNode node) {
		if (!MONSTER_ROOM_FEATURE.equals(node.name)) return false;
		int redirected = 0;
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
						|| !MONSTER_ROOM_HOOKS.equals(call.owner)
						|| !"getRandomMonsterRoomMob".equals(call.name)
						|| !RANDOM_MONSTER_ROOM_MOB.equals(call.desc)) {
					continue;
				}
				call.owner = KERNEL_NEO_WORLDGEN;
				call.name = "randomMonsterRoomMob";
				redirected++;
			}
		}
		if (redirected == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] MonsterRoomFeature now picks its mob through the kernel "
				+ "(%d call site(s)) — NeoForge's data map when it has one, vanilla's own set when it does not. "
				+ "The alternative was the neutered place() this replaces, which meant no dungeon in any world",
				redirected);
		return true;
	}

	private static final String XOROSHIRO_RANDOM_SOURCE = "net/minecraft/world/level/levelgen/XoroshiroRandomSource";
	private static final String BIT_RANDOM_SOURCE = "net/minecraft/world/level/levelgen/BitRandomSource";
	/** 2^-53: the multiplier that turns 53 random bits into a double in [0,1). Exactly representable in both widths. */
	private static final float DOUBLE_UNIT_AS_FLOAT = (float) 0x1.0p-53;
	private static final double DOUBLE_UNIT = 0x1.0p-53;
	/**
	 * Switches the repair off, which puts the game back on the float-rounded draw.
	 *
	 * <p>It exists so gate-m31 can demonstrate its own teeth: a parity gate that has never been seen to go red is
	 * not evidence that the worlds match, only that the comparison ran. With this off, the gate's biome check
	 * must fail.
	 */
	static final String RANDOM_PRECISION_PROPERTY = "forbric.randomSourcePrecision";

	static boolean randomSourcePrecisionEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(RANDOM_PRECISION_PROPERTY, "on"));
	}

	/**
	 * Puts the game's random sources back in double precision.
	 *
	 * <p>Vanilla's two {@code nextDouble()} bodies scale 53 random bits by 2^-53 in double:
	 * {@code nextBits(53); l2d; ldc2_w 1.1102230246251565E-16; dmul}. The merged base does it in FLOAT —
	 * {@code l2f; ldc 1.110223E-16f; fmul; f2d} — in both {@code XoroshiroRandomSource.nextDouble()} and the
	 * {@code BitRandomSource.nextDouble()} default that {@code LegacyRandomSource} and {@code WorldgenRandom}
	 * inherit. The constant is right (2^-53 is exact as a float); the {@code l2f} is not, because it crushes a
	 * 53-bit mantissa into 24.
	 *
	 * <p>Two costs, and the second one is a contract violation rather than a rounding difference:
	 * <ul>
	 * <li>EVERY sample differs from vanilla's — measured over a million draws, one million differed, worst
	 * relative error 5.95e-8. {@code ImprovedNoise}'s constructor spends three {@code nextDouble() * 256.0} calls
	 * on {@code xo/yo/zo}, so every Perlin octave's origin is displaced and the whole density field moves with it.
	 * A same-seed A/B against pure vanilla 26.2 (both sides run twice, because vanilla's own block output is only
	 * reproducible where features do not read their neighbours) measured it: biomes differ in 11 of 1764 chunks
	 * and heightmaps in 90 of 400 fully generated ones, where vanilla against itself differs in 0 and 10.</li>
	 * <li>{@code nextDouble()} can return exactly {@code 1.0}, for every {@code bits >= 9007198986305536} — about
	 * one draw in 2^25. Every caller in the game assumes the half-open range; an index computed as
	 * {@code (int)(nextDouble() * size)} is then off the end of its array.</li>
	 * </ul>
	 *
	 * <p>This is not a patch either ecosystem wrote. {@code patched-mc-forge-26.2.jar} carries vanilla's
	 * {@code l2d/dmul}; {@code patched-mc-neoforge-26.2.jar} carries the float form, which is what NeoForge's
	 * decompile-recompile pipeline emitted, and the byte merge kept the NeoForge body. It names no class from
	 * either ecosystem, so {@code merge-conflicts.txt} — which reports conflicts by REFERENCE, on purpose — cannot
	 * see it and never did. That is the general shape to watch for: a purely numeric method can be re-typed by the
	 * pipeline and leave no trace in the conflict ledger.
	 *
	 * <p>Matched by SHAPE across the whole base rather than by a list of two class names, because the pipeline
	 * decides where this lands, not us; the two known sources are declared as REQUIRED anchors so a rebuild that
	 * moves or fixes them is reported rather than passed over in silence.
	 *
	 * <p>Stack depth is the one thing that moves: {@code l2f/fmul} peaks at two slots where {@code l2d/dmul} needs
	 * four. No branch is added and no frame changes, so widening {@code maxStack} is the whole adjustment.
	 */
	private static boolean restoreDoublePrecisionToTheRandomSources(ClassNode node) {
		if (!node.name.startsWith("net/minecraft/") || !randomSourcePrecisionEnabled()) return false;
		int repaired = 0;
		List<String> methods = new ArrayList<>();
		for (MethodNode method : node.methods) {
			boolean touched = false;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn.getOpcode() != Opcodes.L2F) continue;
				AbstractInsnNode constant = nextReal(insn);
				if (!(constant instanceof LdcInsnNode ldc) || !(ldc.cst instanceof Float scale)
						|| scale.floatValue() != DOUBLE_UNIT_AS_FLOAT) {
					continue;
				}
				AbstractInsnNode multiply = nextReal(constant);
				if (multiply == null || multiply.getOpcode() != Opcodes.FMUL) continue;
				AbstractInsnNode widen = nextReal(multiply);
				if (widen == null || widen.getOpcode() != Opcodes.F2D) continue;

				InsnList code = method.instructions;
				InsnNode inDouble = new InsnNode(Opcodes.DMUL);
				code.set(insn, new InsnNode(Opcodes.L2D));
				code.set(constant, new LdcInsnNode(DOUBLE_UNIT));
				code.set(multiply, inDouble);
				code.remove(widen);
				insn = inDouble;
				touched = true;
				repaired++;
			}
			if (touched) {
				method.maxStack += 2;
				methods.add(method.name + method.desc);
			}
		}
		if (repaired == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] %s scales its random bits in double again (%d site(s): %s) — the "
				+ "merged body rounded through float, which displaces every noise octave's origin and lets "
				+ "nextDouble() return exactly 1.0",
				node.name.replace('/', '.'), repaired, String.join(", ", methods));
		return true;
	}

	private static final double HALF_TURN_IN_DEGREES = 180.0;
	/** {@code (double)(float)Math.PI} — what the decompiler wrote where vanilla's source said {@code (float)Math.PI}. */
	private static final double PI_AS_FLOAT = (double) (float) Math.PI;
	/** Vanilla's own constant: the same expression folded in FLOAT at compile time, then widened. */
	private static final double RADIANS_TO_DEGREES = (double) (float) (180.0F / (float) Math.PI);

	/**
	 * Restores the radians-to-degrees constant vanilla folded, which the merged base recomputes at run time.
	 *
	 * <p>Vanilla's source multiplies by a compile-time constant: {@code (double)(180.0F / (float)Math.PI)}, which
	 * javac folds in FLOAT and widens, giving {@code ldc2_w 57.2957763671875; dmul}. The merged base instead
	 * carries the expression — {@code ldc2_w 180.0; dmul; ldc2_w 3.1415927410125732; ddiv} — and evaluates it in
	 * DOUBLE every time, which is a different number: 57.29577791868205. They differ by 1.55e-6, a relative
	 * 2.7e-8, and the merged one is the more accurate of the two. Accuracy is not the question; being the game
	 * the same seed and the same inputs produce elsewhere is.
	 *
	 * <p>45 sites across 31 methods, and they are the ones that turn a direction into a rotation:
	 * {@code Entity.lookAt}, {@code Mob.lookAt}, {@code MoveControl.tick} and its flying, swimming and
	 * mob-specific siblings, {@code LookControl.getYRotD}, {@code Projectile.shoot} and {@code updateRotation},
	 * {@code ProjectileUtil.rotateTowardsMovement}, {@code CommandSourceStack.facing}, the dragon phases,
	 * {@code WitherBoss.aiStep}, {@code SignBlockEntity.isFacingFrontText}. Vanilla 26.2 has ZERO sites of this
	 * shape; the merged base has 45.
	 *
	 * <p>Same origin as {@link #restoreDoublePrecisionToTheRandomSources(ClassNode)} and the same blind spot:
	 * NeoForge's decompile-recompile pipeline wrote the folded constant back out as its expression, the byte
	 * merge kept that body, and because the method names no class from any ecosystem,
	 * {@code merge-conflicts.txt} — which reports conflicts by reference — never mentioned it. A differential
	 * census of all 94,202 shared methods, normalised for everything a recompile may legally change, found
	 * exactly two families of this kind: that one and this one.
	 *
	 * <p>Four instructions become two, the multiply is reused where it stands, and the peak stack only falls, so
	 * nothing about the frame needs adjusting.
	 */
	private static boolean convertRadiansWithVanillasFoldedConstant(ClassNode node) {
		if (!node.name.startsWith("net/minecraft/")) return false;
		int folded = 0;
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof LdcInsnNode degrees) || !Double.valueOf(HALF_TURN_IN_DEGREES).equals(degrees.cst)) {
					continue;
				}
				AbstractInsnNode multiply = nextReal(insn);
				if (multiply == null || multiply.getOpcode() != Opcodes.DMUL) continue;
				AbstractInsnNode circle = nextReal(multiply);
				if (!(circle instanceof LdcInsnNode pi) || !Double.valueOf(PI_AS_FLOAT).equals(pi.cst)) continue;
				AbstractInsnNode divide = nextReal(circle);
				if (divide == null || divide.getOpcode() != Opcodes.DDIV) continue;

				degrees.cst = RADIANS_TO_DEGREES;
				method.instructions.remove(circle);
				method.instructions.remove(divide);
				insn = multiply;
				folded++;
			}
		}
		if (folded == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] %s turns radians into degrees by vanilla's folded constant again "
				+ "(%d site(s)) — the merged body divided by pi at run time, which is a different number in the "
				+ "eighth digit and moves every angle computed from a vector",
				node.name.replace('/', '.'), folded);
		return true;
	}

	private static final String FRIENDLY_BYTE_BUF = "net/minecraft/network/FriendlyByteBuf";
	private static final String REGISTRY_FRIENDLY_BYTE_BUF = "net/minecraft/network/RegistryFriendlyByteBuf";
	private static final String PLAYER_ABILITIES_PACKET = "net/minecraft/network/protocol/game/ServerboundPlayerAbilitiesPacket";
	/** NeoForge's {@code IFriendlyByteBufExtension.writeByte(byte)}: {@code return self().writeByte(value);}, nothing else. */
	private static final String WRITE_BYTE_EXTENSION = "(B)Lnet/minecraft/network/FriendlyByteBuf;";
	/** Vanilla's {@code FriendlyByteBuf.writeByte(int)}, which both vanilla and MinecraftForge's game call. */
	private static final String WRITE_BYTE_VANILLA = "(I)Lnet/minecraft/network/FriendlyByteBuf;";
	static final String VANILLA_WRITE_BYTE_PROPERTY = "forbric.vanillaWriteByte";

	static boolean vanillaWriteByteEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(VANILLA_WRITE_BYTE_PROPERTY, "on"));
	}

	/**
	 * Calls vanilla's {@code FriendlyByteBuf.writeByte(int)} again where the merged body calls NeoForge's
	 * {@code writeByte(byte)}.
	 *
	 * <p>NeoForge's {@code IFriendlyByteBufExtension} declares {@code writeByte(byte)}, which only forwards to
	 * {@code writeByte(int)}. Recompiling vanilla's source with that interface in place, javac binds every
	 * {@code writeByte} handed a {@code byte} to the extension's overload — the more specific one — so NeoForge's game
	 * calls it where vanilla and MinecraftForge's game call {@code writeByte(int)}: fourteen sites in ten network
	 * {@code write} methods, through {@code FriendlyByteBuf} or {@code RegistryFriendlyByteBuf} as vanilla does. The
	 * merge kept NeoForge's bodies, and a mixin anchored on vanilla's call bound nothing: ViaFabricPlus' 1.15.2 ability
	 * flags redirect {@code ServerboundPlayerAbilitiesPacket.write}'s {@code writeByte(int)}, a required injector, so
	 * the strict policy stopped the client as soon as a world loaded.
	 *
	 * <p>The swap changes no behaviour: the same receiver and the same value reach the same method, and a {@code byte}
	 * is already an {@code int} on the operand stack, so no instruction is added and no frame changes. What it costs:
	 * a NeoForge mod anchored on {@code writeByte(byte)} in one of these vanilla methods no longer finds it — no mixin
	 * among the 861 mod jars this was measured on names that overload; ViaFabricPlus' names vanilla's.
	 * {@code -Dforbric.vanillaWriteByte=off} leaves NeoForge's calls.
	 */
	private static boolean callVanillasWriteByteAgain(ClassNode node) {
		if (!node.name.startsWith("net/minecraft/") || !vanillaWriteByteEnabled()) return false;
		int swapped = 0;
		List<String> methods = new ArrayList<>();
		for (MethodNode method : node.methods) {
			boolean touched = false;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
						&& (call.owner.equals(FRIENDLY_BYTE_BUF) || call.owner.equals(REGISTRY_FRIENDLY_BYTE_BUF))
						&& call.name.equals("writeByte")
						&& call.desc.equals(WRITE_BYTE_EXTENSION)) {
					call.desc = WRITE_BYTE_VANILLA;
					touched = true;
					swapped++;
				}
			}
			if (touched) methods.add(method.name + method.desc);
		}
		if (swapped == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] %s writes its bytes through vanilla's FriendlyByteBuf.writeByte(int) "
				+ "again (%d site(s): %s) — NeoForge's recompile bound them to its extension's writeByte(byte), which only "
				+ "forwards there, so a mixin anchored on vanilla's call found nothing",
				node.name.replace('/', '.'), swapped, String.join(", ", methods));
		return true;
	}

	private static final String CHUNK_STATUS = "net/minecraft/world/level/chunk/status/ChunkStatus";
	private static final String CHUNK_SAVE_HEIGHTMAPS = "chunkSaveHeightmaps";
	private static final String HEIGHTMAPS_AFTER = "heightmapsAfter";
	private static final String ENUM_SET_DESC = "Ljava/util/EnumSet;";
	static final String SAVED_HEIGHTMAPS_PROPERTY = "forbric.vanillaSavedHeightmaps";

	static boolean savedHeightmapsEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(SAVED_HEIGHTMAPS_PROPERTY, "on"));
	}

	/**
	 * Saves the heightmaps vanilla saves, and no others.
	 *
	 * <p>NeoForge gives {@code ChunkStatus} a second heightmap set — {@code chunkSaveHeightmaps}, which is
	 * {@code heightmapsAfter} plus {@code WORLD_SURFACE_WG} and {@code OCEAN_FLOOR_WG} for every status that is
	 * not a full chunk — and points all three of {@code SerializableChunkData}'s uses at it. MinecraftForge's
	 * patched jar does not; vanilla does not. So this is NeoForge's decision, not the pipeline's, and unlike its
	 * other decisions it changes what the world looks like.
	 *
	 * <p>The cost is not the extra bytes. Those two are WORLDGEN heightmaps: {@code ProtoChunk.setBlockState}
	 * stops maintaining them once a chunk passes CARVERS, so from that point they are a snapshot, and vanilla's
	 * answer is to never write them — a reloaded chunk rebuilds them from the blocks it actually has. Written and
	 * read back, they come back stale, and {@code PlacementUtils.HEIGHTMAP_WORLD_SURFACE} and
	 * {@code HEIGHTMAP_TOP_SOLID} are exactly what decide the Y a decoration is placed at. A chunk that was saved
	 * half-generated, unloaded and reloaded then decorates against a height that is no longer true.
	 *
	 * <p>Measured, on one seed, zero mods, five vanilla worlds against five Forbric ones: after the other two
	 * repairs the ONLY difference left that survives the noise filter is five chunks whose {@code WORLD_SURFACE}
	 * heightmap differs, and every one of them is a dead bush — 7 of 5,079 — placed on identical terracotta in
	 * identical badlands, in a chunk near spawn that the server had saved and reloaded. Blocks, block entities,
	 * biomes and structure starts are all identical.
	 *
	 * <p>One instruction's operand: the getter reads the vanilla-shaped field instead of NeoForge's widened one,
	 * which leaves both the write path and the read path agreeing with vanilla. The field and its constructor
	 * stay where they are, so anything that asks NeoForge's own accessor for them still gets an answer.
	 */
	private static boolean saveTheHeightmapsVanillaSaves(ClassNode node) {
		if (!CHUNK_STATUS.equals(node.name) || !savedHeightmapsEnabled()) return false;
		if (!hasField(node, HEIGHTMAPS_AFTER, ENUM_SET_DESC)) return false;
		int rebased = 0;
		for (MethodNode method : node.methods) {
			if (!"getChunkSaveHeightmaps".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof FieldInsnNode read) || read.getOpcode() != Opcodes.GETFIELD
						|| !CHUNK_STATUS.equals(read.owner) || !CHUNK_SAVE_HEIGHTMAPS.equals(read.name)) {
					continue;
				}
				read.name = HEIGHTMAPS_AFTER;
				rebased++;
			}
		}
		if (rebased == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] ChunkStatus now reports vanilla's saved-heightmap set (%d read(s)) "
				+ "— NeoForge widened it with the two worldgen heightmaps, which an unfinished chunk then reloads "
				+ "stale, and those are what decide the Y a decoration is placed at", rebased);
		return true;
	}

	/**
	 * Puts NeoForge's biome/structure modifier pass behind a guard instead of behind a neuter.
	 *
	 * <p>{@code ServerLifecycleHooks.runModifiers} was neutered because {@code neoforge:biome_modifier} was not a
	 * declared datapack registry, and its first instruction is a {@code lookupOrThrow} for exactly that. It IS
	 * declared now — the kernel posts NeoForge's {@code DataPackRegistryEvent.NewRegistry} and both modifier
	 * registries come back among the declared ones — so the neuter costs every NeoForge mod that adds ores, mobs
	 * or features to a biome through {@code data/<ns>/neoforge/biome_modifier/*.json}.
	 *
	 * <p>Simply dropping the neuter is not the same thing, and the difference matters: the merged
	 * {@code DedicatedServer} and {@code IntegratedServer} both call NeoForge's {@code handleServerAboutToStart},
	 * which calls {@code runModifiers} FIRST and posts {@code ServerAboutToStartEvent} after it. An unguarded
	 * {@code lookupOrThrow} there does not cost the modifiers, it costs the boot — and it would do so on a
	 * user's machine, over a registry whose presence depends on what the kernel managed to declare that run.
	 *
	 * <p>So the CALL SITE moves to the kernel, which runs the same private method reflectively inside a
	 * try/catch and reports the modifier COUNTS either way. Counting is the point: "ran without throwing" and
	 * "applied something" are different claims, and only the second one tells a declared-but-empty registry
	 * apart from a working pipeline.
	 */
	private static boolean guardNeoForgesWorldModifierPass(ClassNode node) {
		if (!NEO_SERVER_LIFECYCLE_HOOKS.equals(node.name)) return false;
		int guarded = 0;
		for (MethodNode method : node.methods) {
			if (!"handleServerAboutToStart".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
						|| !NEO_SERVER_LIFECYCLE_HOOKS.equals(call.owner)
						|| !"runModifiers".equals(call.name) || !RUN_MODIFIERS.equals(call.desc)) {
					continue;
				}
				call.owner = KERNEL_NEO_WORLDGEN;
				call.name = "beforeServerStart";
				guarded++;
			}
		}
		if (guarded == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] NeoForge's biome/structure modifier pass now runs through the "
				+ "kernel's guard (%d call site(s)) — it used to be neutered outright, so every mod that changes a "
				+ "biome through a neoforge:biome_modifier did nothing at all", guarded);
		return true;
	}

	/** Removes only source-proved merge delegates that bypass a current public superclass implementation. */
	private boolean dropStubsThatBypassARealSuperclassMethod(ClassNode node) {
		return NativeMergeShapeRepair.production(node, classBytes).dropSuperclassStubs(node);
	}

	/**
	 * Gives the three root game types the capability lifecycle methods their own merged code calls.
	 *
	 * <p>The merge put each root class under NeoForge's {@code AttachmentHolder}, which dropped MinecraftForge's
	 * capability superclass and the two lifecycle methods that came with it — while keeping MinecraftForge's
	 * method BODIES further down. {@code javap} on the merged {@code BlockEntity}: {@code onChunkUnloaded()} is
	 * MinecraftForge's body and its one instruction is {@code invokevirtual BlockEntity.invalidateCaps}, a method
	 * that resolves nowhere. Walking {@code BlockEntity} to {@code Object} finds no declaration, and the one
	 * interface that could supply a default declares only {@code onChunkUnloaded} itself.
	 *
	 * <p>Nothing in the merged base calls that today — NeoForge's half removed the call site — so this is not a
	 * live crash. It is a live TRAP: a MinecraftForge mod's block entity that overrides {@code invalidateCaps} and
	 * calls {@code super}, which is ordinary in storage and machinery mods, links against a method that is not
	 * there and dies at that call with a message naming neither the merge nor the kernel.
	 *
	 * <p>No-ops, deliberately, and this is NOT a capability system. There is nothing here to invalidate or revive:
	 * the merged classes carry no MinecraftForge capability provider. A no-op makes the call link and do the
	 * nothing that is already happening. Actually attaching capabilities means giving these classes a provider,
	 * which is a merge-tool change, not a transformer one.
	 */
	private static boolean addTheMissingCapabilityLifecycleStubs(ClassNode node) {
		if (!CAPABILITY_ROOTS.contains(node.name)) return false;

		boolean changed = false;
		for (String name : new String[] {"invalidateCaps", "reviveCaps"}) {
			if (findMethod(node, name, "()V") != null) continue;

			MethodNode stub = new MethodNode(Opcodes.ACC_PUBLIC, name, "()V", null, null);
			stub.instructions.add(new InsnNode(Opcodes.RETURN));
			stub.maxStack = 0;
			stub.maxLocals = 1;
			node.methods.add(stub);
			changed = true;
		}

		if (changed) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] %s had no capability lifecycle methods while its own merged "
					+ "code still calls them — a MinecraftForge mod overriding one and calling super would have "
					+ "died on a method that resolves nowhere. They now exist and do nothing, which is what is "
					+ "already happening: these classes carry no capability provider.", node.name.replace('/', '.'));
		}
		return changed;
	}

	/**
	 * Fills in a {@code static final Logger} that survived the merge with nothing left to assign it.
	 *
	 * <p>When both families patch the same class, one family's {@code <clinit>} wins whole and the loser's
	 * assignments go with it — including assignments to fields the loser ADDED, which are kept as declarations.
	 * Such a field is then null forever, and there is no diagnostic: the class links, loads and works until
	 * something reads it.
	 *
	 * <p>A scan of the whole merged base finds exactly one logger in this state,
	 * {@code ResourceManagerRegistryLoadTask.LOGGER}, and it is read from the branch that handles a datapack
	 * entry a condition has switched OFF — which is what a Forge-family datapack does whenever it guards content
	 * on another mod being installed. So the branch meant to say "skipping this entry" threw instead, and the
	 * world would not open.
	 *
	 * <p>Only loggers, and only unwritten ones. A logger has one obvious correct value and building it needs
	 * nothing from the class; the other seven unwritten statics in this base carry codecs and callbacks that
	 * cannot be invented here and need the merge itself to stop dropping them.
	 */
	private static boolean giveTheUnwrittenLoggerAValue(ClassNode node) {
		boolean changed = false;
		for (FieldNode field : node.fields) {
			if ((field.access & Opcodes.ACC_STATIC) == 0) continue;
			if (!LOGGER_DESC.equals(field.desc)) continue;
			if (writesStatic(node, field.name)) continue;

			MethodNode clinit = findMethod(node, "<clinit>", "()V");
			if (clinit == null) {
				clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
				clinit.instructions.add(new InsnNode(Opcodes.RETURN));
				node.methods.add(clinit);
			}

			// At the TOP of <clinit>, not before the RETURN: anything else the initialiser does may log, and a
			// repair that lands last would leave exactly the window this is closing.
			InsnList assign = new InsnList();
			assign.add(new LdcInsnNode(Type.getObjectType(node.name)));
			assign.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "org/slf4j/LoggerFactory", "getLogger",
					"(Ljava/lang/Class;)Lorg/slf4j/Logger;", false));
			assign.add(new FieldInsnNode(Opcodes.PUTSTATIC, node.name, field.name, LOGGER_DESC));
			clinit.instructions.insert(assign);
			clinit.maxStack = Math.max(clinit.maxStack, 1);

			ForbricLog.warn("[Forbric/MergedBaseCompat] %s.%s is a logger the merge left with no assignment, so it "
					+ "was null forever and whichever branch reads it threw instead of logging. It is now "
					+ "initialised.", node.name.replace('/', '.'), field.name);
			changed = true;
		}
		return changed;
	}

	/** Whether anything in {@code node} assigns the static field {@code name}. */
	private static boolean writesStatic(ClassNode node, String name) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC
						&& node.name.equals(field.owner) && name.equals(field.name)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Points {@code Mob.getSpawnReason()} at the spawn field the game actually writes.
	 *
	 * <p>The merge left {@code Mob} carrying both families' spawn fields under different names —
	 * {@code spawnType} and {@code spawnReason} — and every producer writes {@code spawnType}. {@code javap} on
	 * the merged {@code Mob}: two {@code putfield spawnType}, zero {@code putfield spawnReason}. So
	 * {@code getSpawnReason()} returned null for every mob that has ever existed.
	 *
	 * <p>What that costs is a whole category of mod behaviour rather than a crash: "was this mob spawned
	 * naturally, from a spawner, by a spawn egg, or by a command" is how mob-drop, anti-farm, difficulty and
	 * quest mods decide whether to act at all, and a null sends every one of them down the same branch — usually
	 * the one that does nothing, silently.
	 *
	 * <p>Only the read moves. The field declaration stays, because an access widener or a mixin may name it, and
	 * removing it would cost more than the dead field does.
	 */
	private static boolean readTheSpawnReasonThatIsActuallyWritten(ClassNode node) {
		if (!"net/minecraft/world/entity/Mob".equals(node.name)) return false;
		if (!hasField(node, "spawnReason", SPAWN_REASON) || !hasField(node, "spawnType", SPAWN_REASON)) return false;

		// If anything ever writes spawnReason, the field is live and must be left alone — the same guard the
		// particle-map reroute uses, and for the same reason: a future base may keep the other family's producer.
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
						&& node.name.equals(field.owner) && "spawnReason".equals(field.name)) {
					return false;
				}
			}
		}

		boolean changed = false;
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
						&& node.name.equals(field.owner) && "spawnReason".equals(field.name)
						&& SPAWN_REASON.equals(field.desc)) {
					field.name = "spawnType";
					changed = true;
				}
			}
		}
		if (changed) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] Mob.getSpawnReason() read a field nothing ever writes, so "
					+ "it answered null for every mob — mods that branch on how a mob was spawned (spawner, egg, "
					+ "command, natural) all took the same branch. It now reads the field the game writes");
		}
		return changed;
	}

	/**
	 * Points {@code getProvider} at the live map instead of the empty {@code providersByName}.
	 *
	 * <p>Only when nothing outside {@code <init>} writes {@code providersByName}: if a base ever keeps
	 * MinecraftForge's {@code register}, the field is live again and must be left alone. The declaration stays
	 * either way — removing it would break any access widener that named it, for no gain.
	 */
	private static void routeGetProviderAtTheLiveMap(ClassNode node) {
		if (!hasField(node, "providersByName", NAME_KEYED)) return;
		for (MethodNode method : node.methods) {
			if ("<init>".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
						&& node.name.equals(field.owner) && "providersByName".equals(field.name)) {
					return; // a live producer survived; nothing to reroute
				}
			}
		}
		MethodNode getProvider = findMethod(node, "getProvider",
				"(Lnet/minecraft/core/particles/ParticleType;)Lnet/minecraft/client/particle/ParticleProvider;");
		if (getProvider == null) return;
		for (AbstractInsnNode insn = getProvider.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
					&& node.name.equals(field.owner) && "providersByName".equals(field.name)
					&& NAME_KEYED.equals(field.desc)) {
				field.name = "providers";
			}
		}
	}

	/**
	 * Gives {@code KeyMapping} vanilla's {@code MAP:Ljava/util/Map;} back, as a view of the mappings by key.
	 *
	 * <p>Both ecosystems re-type vanilla's {@code MAP} to their own {@code KeyMappingLookup}; the merged class keeps
	 * those two ({@link #routeKeyMappingClickToPopulatedLookup}) and not vanilla's, so a mod compiled against vanilla
	 * that reads {@code KeyMapping.MAP} as a {@code Map} gets {@code NoSuchFieldError}. LiquidBounce reads it on every
	 * key press while a screen is open (its inventory movement), so the client died the first time a key was pressed
	 * in a world. Nothing in the merged game reads vanilla's descriptor, so the field is added rather than moved, and
	 * its value is {@code KernelKeyMappingMap}'s view of vanilla's {@code ALL}, which the merged class still keeps
	 * and fills: what vanilla's map holds, grouped on each read.
	 *
	 * <p>Public, because the access wideners that would make vanilla's private field accessible have already run when
	 * this repair adds it to preserve the public field access contract.
	 * Assigned right after {@code ALL} in {@code <clinit>}, before any mapping exists.
	 */
	private static boolean giveKeyMappingItsVanillaMap(ClassNode node) {
		if (!KEY_MAPPING.equals(node.name)) return false;
		if (hasField(node, "MAP", "Ljava/util/Map;") || !hasField(node, "ALL", "Ljava/util/Map;")) return false;
		if (!hasField(node, "MAP", "Lnet/neoforged/neoforge/client/settings/KeyMappingLookup;")) return false;
		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) return false;
		FieldInsnNode all = null;
		for (AbstractInsnNode insn : clinit.instructions) {
			if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC && node.name.equals(put.owner)
					&& "ALL".equals(put.name) && "Ljava/util/Map;".equals(put.desc)) {
				if (all != null) return false;
				all = put;
			}
		}
		if (all == null) return false;
		node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "MAP", "Ljava/util/Map;",
				"Ljava/util/Map<Lcom/mojang/blaze3d/platform/InputConstants$Key;Ljava/util/List<Lnet/minecraft/client/KeyMapping;>;>;",
				null));
		InsnList view = new InsnList();
		view.add(new FieldInsnNode(Opcodes.GETSTATIC, node.name, "ALL", "Ljava/util/Map;"));
		view.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_KEY_MAPPING_MAP, "vanillaView",
				"(Ljava/util/Map;)Ljava/lang/Object;", false));
		view.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/util/Map"));
		view.add(new FieldInsnNode(Opcodes.PUTSTATIC, node.name, "MAP", "Ljava/util/Map;"));
		clinit.instructions.insert(all, view);
		clinit.maxStack = Math.max(clinit.maxStack, 1);
		ForbricLog.info("[Forbric/MergedBaseCompat] KeyMapping.MAP has vanilla's descriptor again, as a view of the key "
				+ "mappings by key — both ecosystems re-typed it to their own KeyMappingLookup, so a mod reading it as "
				+ "vanilla's Map could not link to it");
		return true;
	}

	/**
	 * Gives {@code KeyMapping} back the MinecraftForge-typed accessors the merge dropped, and makes them mean
	 * something.
	 *
	 * <p>Two halves of one defect, both found by onekeyminer dying in its client setup with
	 * {@code AbstractMethodError: KeyMapping.setKeyConflictContext(…IKeyConflictContext) is abstract}.
	 *
	 * <p>First: the merged class kept NeoForge's accessors and MinecraftForge's constructors and FIELDS, but not
	 * MinecraftForge's accessors — an abstract method has no body for the splice to take. Any Forge mod that
	 * configures a keybinding therefore fails, and it fails in a class initializer, so the mod loses everything
	 * downstream of it.
	 *
	 * <p>Second, and the reason re-adding the methods over the MinecraftForge fields would have been worse than
	 * the crash: those fields are DEAD. Every live consumer reads NeoForge's — {@code same()} resolves conflicts
	 * through the NeoForge-typed {@code getKeyConflictContext}, and {@code isActiveAndMatches} /
	 * {@code setToDefault} / {@code isConflictContextAndModifierActive} all delegate into
	 * {@code IKeyMappingExtension}. A setter that wrote the MinecraftForge field would stop the crash and leave
	 * the binding behaving as though the mod had never set a context at all.
	 *
	 * <p>So the MinecraftForge face is adapted onto the NeoForge state, in both directions, through
	 * {@code KernelForgeKeyBindings}. The same reason applies to the MinecraftForge-typed CONSTRUCTORS, which
	 * write only the dead fields and leave the NeoForge ones null — a mod using one gets a mapping whose first
	 * conflict check is a NullPointerException. Each of them gains a tail that mirrors what it wrote into the
	 * fields the game reads.
	 */
	private static boolean giveKeyMappingItsMinecraftForgeFace(ClassNode node) {
		if (!KEY_MAPPING.equals(node.name)) return false;
		// Only when the merge actually split it: both sides' state present, only one side's accessors.
		if (!hasField(node, "keyConflictContext", MF_CONTEXT) || !hasField(node, "keyConflictContext", NEO_CONTEXT)) {
			return false;
		}
		MethodNode existing = findMethod(node, "setKeyConflictContext", "(" + MF_CONTEXT + ")V");
		if (existing != null && java.util.Arrays.stream(existing.instructions.toArray()).anyMatch(i ->
				i instanceof MethodInsnNode call && KERNEL_KEYS.equals(call.owner))) return false;

		addAdapted(node, "setKeyConflictContext", "(" + MF_CONTEXT + ")V", "(" + NEO_CONTEXT + ")V",
				"toNeoContext", MF_CONTEXT, NEO_CONTEXT);
		addAdapted(node, "getKeyConflictContext", "()" + MF_CONTEXT, "()" + NEO_CONTEXT,
				"toForgeContext", NEO_CONTEXT, MF_CONTEXT);
		addAdapted(node, "getKeyModifier", "()" + MF_MODIFIER, "()" + NEO_MODIFIER,
				"toForgeModifier", NEO_MODIFIER, MF_MODIFIER);
		addAdapted(node, "getDefaultKeyModifier", "()" + MF_MODIFIER, "()" + NEO_MODIFIER,
				"toForgeModifier", NEO_MODIFIER, MF_MODIFIER);
		addSetKeyModifierAndCode(node);
		int mirrored = mirrorForgeConstructorsIntoTheLiveFields(node);

		ForbricLog.warn("[Forbric/MergedBaseCompat] gave KeyMapping its MinecraftForge accessors back and pointed "
				+ "them at the NeoForge state the game actually reads — the merge kept both ecosystems' fields but "
				+ "only one side's accessors, and the other side's fields are read by nothing (%d constructor(s) "
				+ "also mirrored)", mirrored);
		return true;
	}

	/**
	 * Adds {@code name+forgeDesc} as a one-line delegate to {@code name+neoDesc}, converting through the kernel.
	 *
	 * <p>A getter pair differs only in return type, which no Java source can express and the JVM is perfectly
	 * happy with — the descriptor is part of the identity.
	 */
	private static void addAdapted(ClassNode node, String name, String forgeDesc, String neoDesc,
			String converter, String fromDesc, String toDesc) {
		MethodNode previous = findMethod(node, name, forgeDesc);
		if (previous != null) node.methods.remove(previous);
		boolean setter = forgeDesc.endsWith(")V");
		MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, name, forgeDesc, null, null);
		m.visitVarInsn(Opcodes.ALOAD, 0);
		if (setter) {
			m.visitVarInsn(Opcodes.ALOAD, 1);
			m.visitMethodInsn(Opcodes.INVOKESTATIC, KERNEL_KEYS, converter,
					"(Ljava/lang/Object;)Ljava/lang/Object;", false);
			m.visitTypeInsn(Opcodes.CHECKCAST, internal(toDesc));
			m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, node.name, name, neoDesc, false);
			m.visitInsn(Opcodes.RETURN);
			m.maxStack = 2;
			m.maxLocals = 2;
		} else {
			m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, node.name, name, neoDesc, false);
			m.visitMethodInsn(Opcodes.INVOKESTATIC, KERNEL_KEYS, converter,
					"(Ljava/lang/Object;)Ljava/lang/Object;", false);
			m.visitTypeInsn(Opcodes.CHECKCAST, internal(toDesc));
			m.visitInsn(Opcodes.ARETURN);
			m.maxStack = 1;
			m.maxLocals = 1;
		}
		node.methods.add(m);
	}

	/** The two-argument setter, whose second argument passes through untouched. */
	private static void addSetKeyModifierAndCode(ClassNode node) {
		String forgeDesc = "(" + MF_MODIFIER + INPUT_KEY + ")V";
		String neoDesc = "(" + NEO_MODIFIER + INPUT_KEY + ")V";
		MethodNode previous = findMethod(node, "setKeyModifierAndCode", forgeDesc);
		if (previous != null) node.methods.remove(previous);
		if (findMethod(node, "setKeyModifierAndCode", neoDesc) == null) return;
		MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, "setKeyModifierAndCode", forgeDesc, null, null);
		m.visitVarInsn(Opcodes.ALOAD, 0);
		m.visitVarInsn(Opcodes.ALOAD, 1);
		m.visitMethodInsn(Opcodes.INVOKESTATIC, KERNEL_KEYS, "toNeoModifier",
				"(Ljava/lang/Object;)Ljava/lang/Object;", false);
		m.visitTypeInsn(Opcodes.CHECKCAST, internal(NEO_MODIFIER));
		m.visitVarInsn(Opcodes.ALOAD, 2);
		m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, node.name, "setKeyModifierAndCode", neoDesc, false);
		m.visitInsn(Opcodes.RETURN);
		m.maxStack = 3;
		m.maxLocals = 3;
		node.methods.add(m);
	}

	/**
	 * Copies what a MinecraftForge-typed constructor wrote into the fields the game reads.
	 *
	 * <p>Appended before every RETURN rather than woven into the assignments: the constructor may write its
	 * fields in any order, and only at the end is the final value known. Fields, not the new setters — a setter
	 * would re-enter the lookup registration the constructor has already done.
	 */
	private static int mirrorForgeConstructorsIntoTheLiveFields(ClassNode node) {
		String forgeLookup = "L" + ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.FORGE) + ";";
		String neoLookup = "L" + ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.NEOFORGE) + ";";

		int mirrored = 0;
		for (MethodNode m : node.methods) {
			if (!"<init>".equals(m.name) || m.instructions == null) continue;
			if (!m.desc.contains(MF_CONTEXT) && !m.desc.contains(MF_MODIFIER)) continue;
			if (java.util.Arrays.stream(m.instructions.toArray()).anyMatch(i -> i instanceof MethodInsnNode call
					&& KERNEL_KEYS.equals(call.owner))) continue;

			// WHERE, not just what. The constructor's own tail registers the binding:
			//
			//     88  ALL.put(name, this)
			//     99  GETSTATIC KeyMapping.MAP : Lnet/minecraftforge/.../KeyMappingLookup;
			//    102  ALOAD key ; ALOAD this
			//    105  INVOKEVIRTUAL  net/minecraftforge/.../KeyMappingLookup.put(Key, KeyMapping)V
			//    108  RETURN
			//
			// and that put reads the mapping back through getKeyModifier() — the MinecraftForge-faced accessor
			// this transformer adds, which reads the NEOFORGE field. Mirroring before the RETURN put the write
			// AFTER the read, so the Neo field was still null at offset 105, toForgeModifier answered for a null,
			// and Forge's lookup did computeIfAbsent on the result. Every Forge-typed key binding died in its
			// own <clinit> with an NPE raised inside MinecraftForge's code.
			//
			// So the mirror goes before the FIRST access of either lookup, and if there is none it falls back to
			// the RETURNs — the shorter constructors delegate and have no put of their own.
			AbstractInsnNode anchor = firstLookupAccess(m, forgeLookup, neoLookup);
			boolean any = false;
			if (anchor != null) {
				m.instructions.insertBefore(anchor, mirrorFields(node));
				any = true;
			} else {
				for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
					if (insn.getOpcode() != Opcodes.RETURN) continue;
					m.instructions.insertBefore(insn, mirrorFields(node));
					any = true;
				}
			}

			// And the registration itself. Both getAll overloads read NeoForge's MAP (routeKeyMappingClickToPopulatedLookup
			// points the last one that did not at it), so a binding put into MinecraftForge's lookup is in a map
			// nothing ever reads: the key would exist, bind, show in the Controls screen and never fire. The two
			// put methods are descriptor-identical — (InputConstants$Key, KeyMapping)V — so this is a field
			// descriptor and an owner, nothing more.
			if (retargetLookupRegistration(m, forgeLookup, neoLookup)) any = true;

			if (any) {
				m.maxStack = Math.max(m.maxStack, 3);
				mirrored++;
			}
		}
		return mirrored;
	}

	/** The three field copies, as one list. Built per insertion point because an InsnList can only be added once. */
	private static InsnList mirrorFields(ClassNode node) {
		InsnList mirror = new InsnList();
		mirror.add(field(node, "keyConflictContext", MF_CONTEXT, NEO_CONTEXT, "toNeoContext"));
		mirror.add(field(node, "keyModifier", MF_MODIFIER, NEO_MODIFIER, "toNeoModifier"));
		mirror.add(field(node, "keyModifierDefault", MF_MODIFIER, NEO_MODIFIER, "toNeoModifier"));
		return mirror;
	}

	/** The first read of either family's {@code MAP}, which is where the constructor starts registering. */
	private static AbstractInsnNode firstLookupAccess(MethodNode m, String forgeLookup, String neoLookup) {
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.GETSTATIC && insn instanceof FieldInsnNode field
					&& "MAP".equals(field.name)
					&& (forgeLookup.equals(field.desc) || neoLookup.equals(field.desc))) {
				return insn;
			}
		}
		return null;
	}

	/** Points a constructor's own {@code MAP.put} at the lookup the game reads. True when anything moved. */
	private static boolean retargetLookupRegistration(MethodNode m, String forgeLookup, String neoLookup) {
		boolean changed = false;
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.GETSTATIC && insn instanceof FieldInsnNode field
					&& "MAP".equals(field.name) && forgeLookup.equals(field.desc)) {
				field.desc = neoLookup;
				changed = true;
			} else if (insn instanceof MethodInsnNode call && "put".equals(call.name)
					&& ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.FORGE).equals(call.owner)) {
				call.owner = ForeignType.KEY_MAPPING_LOOKUP.internal(Ecosystem.NEOFORGE);
				changed = true;
			}
		}
		return changed;
	}

	/** {@code this.<neo> = convert(this.<forge>)}, or nothing when either field is absent. */
	private static InsnList field(ClassNode node, String name, String fromDesc, String toDesc, String converter) {
		InsnList out = new InsnList();
		if (!hasField(node, name, fromDesc) || !hasField(node, name, toDesc)) return out;
		out.add(new VarInsnNode(Opcodes.ALOAD, 0));
		out.add(new VarInsnNode(Opcodes.ALOAD, 0));
		out.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, name, fromDesc));
		out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_KEYS, converter,
				"(Ljava/lang/Object;)Ljava/lang/Object;", false));
		out.add(new TypeInsnNode(Opcodes.CHECKCAST, internal(toDesc)));
		out.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, name, toDesc));
		return out;
	}

	private static final String BLOCK_COLORS_CLASS = "net/minecraft/client/color/block/BlockColors";
	private static final String ITEM_COLORS_CLASS = "net/minecraft/client/color/item/ItemColors";
	private static final String FORGE_REGISTRIES_CLASS = "net/minecraftforge/registries/ForgeRegistries";
	private static final String FORGE_DELEGATE_DESC = "(Ljava/lang/Object;)Lnet/minecraft/core/Holder$Reference;";

	/**
	 * Both colour tables file a handler under the thing {@code register} was handed — a {@code Block} for
	 * {@code BlockColors}, an {@code ItemLike} for {@code ItemColors} — but the merged {@code getColor} asks
	 * {@code ForgeRegistries.*.getDelegateOrThrow(...)} first and looks up the resulting
	 * {@code Holder.Reference}. The map is keyed one way and queried another, so <em>every</em> lookup misses and
	 * every tinted sprite draws its raw greyscale texture: grass_block_top grey, leaves grey, redstone dust and
	 * spawn eggs white. Dropping the delegate step leaves the single key both halves already agree on; the
	 * delegate carried nothing the map read needed.
	 */
	private static boolean keyTheColourMapByWhatItStores(ClassNode node) {
		if (!BLOCK_COLORS_CLASS.equals(node.name) && !ITEM_COLORS_CLASS.equals(node.name)) return false;
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (!"getColor".equals(method.name) || method.instructions.size() == 0) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(), next; insn != null; insn = next) {
				next = insn.getNext();
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEINTERFACE) continue;
				if (!"getDelegateOrThrow".equals(call.name) || !FORGE_DELEGATE_DESC.equals(call.desc)) continue;
				// The registry load and the call are NOT adjacent: the argument is computed between them
				// (aload_1; invokevirtual BlockState.getBlock), so the GETSTATIC has to be found by walking back.
				AbstractInsnNode registry = call.getPrevious();
				for (int back = 0; registry != null && back < 8; back++) {
					if (registry instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC
							&& FORGE_REGISTRIES_CLASS.equals(field.owner)) {
						break;
					}
					registry = registry.getPrevious();
				}
				if (!(registry instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.GETSTATIC
						|| !FORGE_REGISTRIES_CLASS.equals(field.owner)) continue;
				method.instructions.remove(registry);
				method.instructions.remove(call);
				changed = true;
				ForbricLog.warn("[" + node.name + "] getColor looked its handler up as a Holder.Reference through "
						+ FORGE_REGISTRIES_CLASS + " while register stores it under the block or item itself, so every "
						+ "tint missed and every tinted sprite drew its raw greyscale texture; the delegate step is "
						+ "gone and the lookup now uses the key the map is written with");
			}
		}
		return changed;
	}

	/** {@code Lsome/Type;} to {@code some/Type}. */
	private static String internal(String descriptor) {
		return descriptor.substring(1, descriptor.length() - 1);
	}

	/** Removes source-proved delegates only when the complete default hierarchy has one dispatch target. */
	private boolean dropInterfaceDefaultShadowingOverrides(ClassNode node) {
		return NativeMergeShapeRepair.production(node, classBytes).dropDefaultStubs(node);
	}

	/**
	 * Sends the block-placement hook to NeoForge, whose type the merged snapshot list actually has.
	 *
	 * <p>{@code Level.capturedBlockSnapshots} survived the merge as
	 * {@code ArrayList<net.neoforged.neoforge.common.util.BlockSnapshot>} — NeoForge's element type won, and there is
	 * only ONE such field. But {@code ItemStack.useOn} kept calling MINECRAFTFORGE's
	 * {@code ForgeHooks.onPlaceItemIntoWorld}, which drains that same list expecting
	 * {@code net.minecraftforge.common.util.BlockSnapshot}. So placing ANY block threw
	 * {@code ClassCastException: neoforge…BlockSnapshot cannot be cast to minecraftforge…BlockSnapshot} on the
	 * server thread while handling {@code use_item_on} — the integrated server died the instant you right-clicked.
	 *
	 * <p>{@code CommonHooks.onPlaceItemIntoWorld(UseOnContext)} is NeoForge's counterpart with an IDENTICAL
	 * descriptor, so retargeting the {@code invokestatic} is type-exact and makes the consumer match the producer.
	 * Cost: MinecraftForge mods' {@code BlockEvent.EntityPlaceEvent} no longer fires (NeoForge's does). That is the
	 * same trade the merge already made for the snapshot type itself — the alternative is that nobody can place
	 * anything at all.
	 */
	private static boolean routePlaceItemHookToNeoForge(ClassNode node) {
		if (!node.name.startsWith("net/minecraft/") || node.methods == null) return false;

		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (method.instructions == null) continue;

			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC) continue;
				if (!"net/minecraftforge/common/ForgeHooks".equals(call.owner)
						|| !"onPlaceItemIntoWorld".equals(call.name)) {
					continue;
				}
				call.owner = "net/neoforged/neoforge/common/CommonHooks";
				changed = true;
			}
		}
		if (!changed) return false;

		ForbricLog.warn("[Forbric/MergedBaseCompat] routed %s's block-placement hook to NeoForge — the merged "
				+ "Level.capturedBlockSnapshots holds NeoForge BlockSnapshots, so MinecraftForge's hook threw "
				+ "ClassCastException on every block placed", node.name.replace('/', '.'));
		return true;
	}

	private static final String STACK_COUNT_MESSAGE = "The stack count must be 1";

	/**
	 * Lets a creative tab SKIP an empty stack instead of aborting the whole creative menu.
	 *
	 * <p>{@code CreativeModeTab.Output.accept(ItemLike)} turns its argument into {@code new ItemStack(itemLike)},
	 * which collapses to {@code ItemStack.EMPTY} (count 0) whenever the block has no item form. NeoForge's output
	 * wrapper treats that as a programming error and throws {@code IllegalArgumentException: The stack count must
	 * be 1}; MinecraftForge's path just drops the entry.
	 *
	 * <p>On the merged base NeoForge won {@code CreativeModeTab.buildContents}, so a MINECRAFTFORGE mod's tab is
	 * validated by NEOFORGE's stricter contract — a cross-ecosystem split like the Forge/NeoForge {@code FluidType}
	 * one. Macaw's Bridges feeds its blocks in with {@code accept(ItemLike)}, one of them has no item, and the throw
	 * propagated out of {@code CreativeModeTabs.buildAllTabContents} into
	 * {@code CreativeModeInventoryScreen.<init>} — so opening the creative menu at all crashed the client, and NO
	 * tab (vanilla or modded) was reachable.
	 *
	 * <p>Rewriting the throw to a {@code return} makes the wrapper drop that one entry and keep building, which is
	 * the MinecraftForge behaviour the mod was written against. Only the throw is replaced; the count==1 fast path
	 * is untouched, so well-formed stacks still take the normal route.
	 */
	private static boolean tolerateEmptyCreativeTabStacks(ClassNode node) {
		if (!"net/neoforged/neoforge/event/EventHooks".equals(node.name) || node.methods == null) return false;

		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (!method.name.startsWith("lambda$onCreativeModeTabBuildContents$")) continue;
			changed |= replaceStackCountThrowWithReturn(method);
		}
		if (!changed) return false;

		ForbricLog.warn("[Forbric/MergedBaseCompat] creative-tab output now SKIPS empty stacks instead of throwing "
				+ "— NeoForge won CreativeModeTab.buildContents on the merged base and its stricter contract was "
				+ "aborting the whole creative menu for MinecraftForge mods (Macaw's Bridges)");
		return true;
	}

	/** Replaces {@code throw new IllegalArgumentException("The stack count must be 1")} with a plain {@code return}. */
	private static boolean replaceStackCountThrowWithReturn(MethodNode method) {
		for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof LdcInsnNode ldc) || !STACK_COUNT_MESSAGE.equals(ldc.cst)) continue;

			AbstractInsnNode start = insn;
			while (start != null && !(start.getOpcode() == Opcodes.NEW && start instanceof TypeInsnNode type
					&& "java/lang/IllegalArgumentException".equals(type.desc))) {
				start = start.getPrevious();
			}
			AbstractInsnNode end = insn;
			while (end != null && end.getOpcode() != Opcodes.ATHROW) {
				end = end.getNext();
			}
			if (start == null || end == null) continue;

			// The whole new/dup/ldc/<init>/athrow run pushes and consumes only its own operands, so swapping it for a
			// RETURN leaves the stack exactly as the following frames already describe it.
			method.instructions.insertBefore(start, new MethodInsnNode(Opcodes.INVOKESTATIC,
					"net/forbric/kernel/boot/KernelLifecycle", "onCreativeTabEntrySkipped", "()V", false));
			method.instructions.insertBefore(start, new InsnNode(Opcodes.RETURN));
			for (AbstractInsnNode cur = start; cur != null;) {
				AbstractInsnNode next = cur == end ? null : cur.getNext();
				method.instructions.remove(cur);
				cur = next;
			}
			return true;
		}
		return false;
	}

	private static boolean hasMethod(ClassNode node, String name, String desc) {
		for (MethodNode method : node.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return true;
		}
		return false;
	}

	/**
	 * MinecraftForge's network channels pick the vanilla packet type for an outgoing payload from
	 * {@code Connection.getProtocol()}, which reads a Forge-added {@code outboundProtocol} field. Forge's patch keeps
	 * that field current from inside {@code setupOutboundProtocol} — a lambda chained onto the pipeline task — and
	 * NeoForge won the merge of that method, so the lambda survives in the class and nothing calls it. The
	 * constructor still seeds the field with the handshake protocol on the CLIENT flow (the server flow leaves it
	 * null, and {@code getProtocol} then falls back to the inbound field, which the merged
	 * {@code setupInboundProtocol} does maintain — so the server side never showed this). A Forbric client thus
	 * reports HANDSHAKING for the life of the connection and every Forge channel send from the client throws
	 * "Unsupported protocol HANDSHAKING in Forge Networking Channel" — its own channel declaration
	 * ({@code ChannelListManager.addChannels}) first of all, so the server's {@code Channel.isRemotePresent} never
	 * saw the client's channels.
	 *
	 * <p>Store the new protocol at the head of {@code setupOutboundProtocol}. Synchronous rather than
	 * pipeline-ordered, which for this field's one reader is the better contract: a payload built after the switch
	 * must already be a packet of the new protocol, because the pipeline task is queued ahead of it.
	 */
	private static boolean keepForgeOutboundProtocolCurrent(ClassNode node) {
		if (!"net/minecraft/network/Connection".equals(node.name)) return false;
		String protocolInfo = "Lnet/minecraft/network/ProtocolInfo;";
		if (!hasField(node, "outboundProtocol", protocolInfo)) return false;
		MethodNode setup = findMethod(node, "setupOutboundProtocol", "(" + protocolInfo + ")V");
		if (setup == null) return false;

		// Coherent already (a single-ecosystem base, or a merge that kept Forge's body): the method stores the field
		// itself, or still chains the lambda that does.
		if (writesField(setup, "outboundProtocol")) return false;
		for (AbstractInsnNode insn = setup.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof InvokeDynamicInsnNode indy)) continue;
			for (Object arg : indy.bsmArgs) {
				if (arg instanceof Handle handle && node.name.equals(handle.getOwner())) {
					MethodNode lambda = findMethod(node, handle.getName(), handle.getDesc());
					if (lambda != null && writesField(lambda, "outboundProtocol")) return false;
				}
			}
		}

		InsnList store = new InsnList();
		store.add(new VarInsnNode(Opcodes.ALOAD, 0));
		store.add(new VarInsnNode(Opcodes.ALOAD, 1));
		store.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, "outboundProtocol", protocolInfo));
		setup.instructions.insert(store);
		setup.maxStack = Math.max(setup.maxStack, 2);
		ForbricLog.warn("[Forbric/MergedBaseCompat] Connection.setupOutboundProtocol now updates MinecraftForge's "
				+ "outboundProtocol — the merge dropped the lambda that did, so a client Connection reported HANDSHAKING "
				+ "forever and every Forge channel send from the client threw");
		return true;
	}

	private static boolean writesField(MethodNode method, String fieldName) {
		for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.PUTFIELD && insn instanceof FieldInsnNode field && fieldName.equals(field.name)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Stops the block-breaking overlay from crashing the render frame.
	 *
	 * <p>{@code LevelExtractor.extractBlockDestroyAnimation} asks the level for MinecraftForge's
	 * {@code ModelDataManager} and dereferences it without a check. On a single-ecosystem base that is safe, because
	 * Forge's own {@code ClientLevel} patch overrides the accessor; on the merged base NeoForge's override won, and
	 * because the two return different types it does not override Forge's at all — so the call lands on Forge's
	 * interface default, whose whole body is {@code return null}. Every frame drawn while any block is being broken
	 * then dies with "Description: Render Frame", which is why this only showed up once, in a run where a break
	 * animation happened to be on screen.
	 *
	 * <p>There is nothing to route it to: no path on this base ever builds a Forge-typed manager, so no Forge-typed
	 * model data exists to find. The call therefore becomes the value Forge's own lookup returns for a position it
	 * is not tracking — {@code ModelData.EMPTY} — which is what the overlay would have drawn with anyway. A mod's
	 * dynamic model data still reaches the block itself through NeoForge's manager, which the level does have; only
	 * the break overlay draws with defaults.
	 */
	private static boolean surviveTheMissingForgeModelDataManager(ClassNode node) {
		if (!"net/minecraft/client/renderer/extract/LevelExtractor".equals(node.name)) return false;

		boolean changed = false;
		for (MethodNode m : node.methods) {
			List<MethodInsnNode> lookups = new ArrayList<>();
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn.getOpcode() == Opcodes.INVOKEVIRTUAL && insn instanceof MethodInsnNode call
						&& FORGE_MODEL_DATA_MANAGER.equals(call.owner) && "getAtOrEmpty".equals(call.name)) {
					lookups.add(call);
				}
			}
			for (MethodInsnNode lookup : lookups) {
				// The receiver expression, exactly: ALOAD this; GETFIELD level; INVOKEVIRTUAL getModelDataManager;
				// then the position argument. Anything else means the method was rewritten upstream — leave it be.
				AbstractInsnNode pos = previousRealInsn(lookup);
				AbstractInsnNode manager = previousRealInsn(pos);
				AbstractInsnNode level = previousRealInsn(manager);
				AbstractInsnNode self = previousRealInsn(level);
				if (pos == null || pos.getOpcode() != Opcodes.ALOAD
						|| !(manager instanceof MethodInsnNode get) || !"getModelDataManager".equals(get.name)
						|| level == null || level.getOpcode() != Opcodes.GETFIELD
						|| self == null || self.getOpcode() != Opcodes.ALOAD) {
					continue;
				}
				// The constant goes in where the receiver expression began, BEFORE the five are unlinked: a removed
				// node's neighbours are no longer a usable anchor.
				m.instructions.insertBefore(self,
						new FieldInsnNode(Opcodes.GETSTATIC, FORGE_MODEL_DATA, "EMPTY", "L" + FORGE_MODEL_DATA + ";"));
				for (AbstractInsnNode dead : new AbstractInsnNode[] {self, level, manager, pos, lookup}) {
					m.instructions.remove(dead);
				}
				changed = true;
			}
		}
		if (!changed) return false;
		ForbricLog.warn("[Forbric/MergedBaseCompat] the block-breaking overlay no longer asks for MinecraftForge's "
				+ "model-data manager — NeoForge won the level's accessor, so Forge's returned null and every frame "
				+ "drawn while a block was being broken crashed the game");
		return true;
	}

	private static final String FORGE_MODEL_DATA_MANAGER = "net/minecraftforge/client/model/data/ModelDataManager";
	private static final String FORGE_MODEL_DATA = "net/minecraftforge/client/model/data/ModelData";
	/** Forge-only, like {@link #FORGE_MODEL_DATA}: NeoForge has no INBTBuilder, so ForeignType has no pair for it. */
	private static final String FORGE_NBT_BUILDER = "net/minecraftforge/common/util/INBTBuilder$Builder";
	private static final String NBT_BUILDER_FACTORY_DESC = "()L" + FORGE_NBT_BUILDER + ";";

	/**
	 * Takes the loader brand out of the window title.
	 *
	 * <p>{@code Minecraft.createTitle} builds "Minecraft" and then, when the game reports itself as modified, splices
	 * in a space, the loader's name and an asterisk before the version — so the merged base, whose title patch is
	 * NeoForge's, puts "NeoForge" on the window of an instance that is running Fabric, MinecraftForge and NeoForge
	 * mods side by side. Naming one of the three is worse than naming none.
	 *
	 * <p>The brand and its leading space go; the asterisk stays, which is vanilla's own mark for a modified game and
	 * leaves the title reading "Minecraft* 26.2". Only that one append chain is touched, so a title patch that
	 * changes shape is left alone rather than half-rewritten.
	 */
	private static final String ITEM_STACK = "net/minecraft/world/item/ItemStack";
	private static final String FORGE_EVENT_FACTORY = "net/minecraftforge/event/ForgeEventFactory";
	private static final String ON_ITEM_TOOLTIP = "onItemTooltip";
	private static final String TOOLTIP_BRIDGE = "net/forbric/kernel/runtime/KernelItemTooltips";
	private static final String TOOLTIP_BRIDGE_DESC =
			"(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/player/Player;Ljava/util/List;"
					+ "Lnet/minecraft/world/item/TooltipFlag;Lnet/minecraft/world/item/Item$TooltipContext;"
					+ "Lnet/minecraft/world/item/component/TooltipDisplay;)V";

	/**
	 * Posts NeoForge's {@code ItemTooltipEvent} beside MinecraftForge's, on the same list.
	 *
	 * <p>{@code getTooltipLines} carries exactly one event call and it is MinecraftForge's. NeoForge's event is
	 * never constructed, so a NeoForge mod that appends a tooltip line appends it to nothing — Architectury and
	 * RarityCore both do, and the only symptom either produced was a load-report row.
	 *
	 * <p>Inserted AFTER MinecraftForge's call rather than before, so each family sees the tooltip in the order its
	 * own loader gives it. The six arguments are read from the frame the call site already has: the stack is
	 * {@code this}, the player and flag are the ones MinecraftForge's call is loading, and the context and display
	 * are the method's first parameter and its display local — so a listener asking for either gets the real one.
	 */
	private static boolean postNeoForgesItemTooltipEvent(ClassNode node) {
		if (!ITEM_STACK.equals(node.name)) return false;

		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (!"getTooltipLines".equals(method.name)) continue;
			// Already posted: a second pass over a repaired class must leave it exactly as it is, or the event
			// fires twice and every NeoForge tooltip line appears twice.
			for (AbstractInsnNode insn : method.instructions.toArray()) {
				if (insn instanceof MethodInsnNode done && TOOLTIP_BRIDGE.equals(done.owner)) return false;
			}
			for (AbstractInsnNode insn : method.instructions.toArray()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC) continue;
				if (!FORGE_EVENT_FACTORY.equals(call.owner) || !ON_ITEM_TOOLTIP.equals(call.name)) continue;

				// The four operands MinecraftForge's call is about to consume, in its own order, reconstructed from
				// the frame: this, player, list, flag. Their local slots are the ones the call site loads, so they
				// are read off the preceding loads rather than assumed.
				List<VarInsnNode> loads = precedingLoads(insn, 4);
				if (loads.size() != 4) continue;
				VarInsnNode display = displayLocal(method);
				if (display == null) continue;

				InsnList post = new InsnList();
				for (VarInsnNode load : loads) post.add(new VarInsnNode(Opcodes.ALOAD, load.var));
				post.add(new VarInsnNode(Opcodes.ALOAD, 1));
				post.add(new VarInsnNode(Opcodes.ALOAD, display.var));
				post.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TOOLTIP_BRIDGE, "postNeoForge",
						TOOLTIP_BRIDGE_DESC, false));
				// After the POP that discards MinecraftForge's returned event, so the stack is empty here.
				AbstractInsnNode after = insn.getNext();
				while (after != null && after.getOpcode() == Opcodes.POP) after = after.getNext();
				method.instructions.insertBefore(after != null ? after : insn.getNext(), post);
				changed = true;
				break;
			}
		}
		if (changed) {
			ForbricLog.info("[Forbric/MergedBaseCompat] %s.getTooltipLines now posts NeoForge's ItemTooltipEvent "
					+ "beside MinecraftForge's, on the same list — the merged body carries only MinecraftForge's "
					+ "call, so a NeoForge mod's tooltip lines went into a list nobody built", node.name);
		}
		return changed;
	}

	/** The {@code n} consecutive ALOADs immediately before {@code call}, in source order, or fewer. */
	private static List<VarInsnNode> precedingLoads(AbstractInsnNode call, int n) {
		java.util.Deque<VarInsnNode> loads = new java.util.ArrayDeque<>();
		AbstractInsnNode cursor = call.getPrevious();
		while (cursor != null && loads.size() < n) {
			if (cursor.getOpcode() == Opcodes.ALOAD && cursor instanceof VarInsnNode load) loads.addFirst(load);
			else if (cursor.getOpcode() >= 0) break;
			cursor = cursor.getPrevious();
		}
		return new ArrayList<>(loads);
	}

	/** The {@code TooltipDisplay} local, by its declared type in the method's own variable table. */
	private static VarInsnNode displayLocal(MethodNode method) {
		if (method.localVariables == null) return null;
		for (LocalVariableNode local : method.localVariables) {
			if ("Lnet/minecraft/world/item/component/TooltipDisplay;".equals(local.desc)) {
				return new VarInsnNode(Opcodes.ALOAD, local.index);
			}
		}
		return null;
	}

	private static final String ATTRIBUTE_MODIFIERS_TYPE = "net/minecraft/world/item/component/ItemAttributeModifiers";
	private static final String DATA_COMPONENTS = "net/minecraft/core/component/DataComponents";
	private static final String NEO_ATTRIBUTES = "getAttributeModifiers";

	/**
	 * Gives an item's attributes back to the mod that computes them — which is what elytra flight hangs off.
	 *
	 * <p>The merge split one mechanism down the middle. {@code LivingEntity.canGlide} came from NeoForge, and
	 * NeoForge's version does not look at the item at all: it asks whether the entity has the
	 * {@code neoforge:gliding_flight} attribute above zero. {@code ItemStack.forEachModifier} came from vanilla
	 * (Forge leaves it alone), and vanilla's version reads the raw {@code ATTRIBUTE_MODIFIERS} component. NeoForge's
	 * version calls {@code getAttributeModifiers()}, whose whole purpose is to post
	 * {@code ItemAttributeModifierEvent} — and {@code NeoForgeMod.onItemAttributeModifiers} is the ONLY thing
	 * anywhere that adds the gliding attribute, off the item's {@code minecraft:glider} component.
	 *
	 * <p>So the producer was on one side of the merge and the consumer on the other: the attribute is a
	 * {@code BooleanAttribute} defaulting to false, nothing ever raises it, {@code canGlide()} is permanently
	 * false, {@code tryToStartFallFlying} refuses and {@code updateFallFlying} clears the flag every tick. Elytra
	 * simply does not work, with no error anywhere.
	 *
	 * <p>The damage is wider than elytra — every mod that adds a modifier through that event was being ignored, and
	 * elytra is only the case vanilla itself routes through it. The repair points the read at NeoForge's computed
	 * answer: four instructions become one, same stack shape, no branch and no frame.
	 *
	 * <p>The merge-conflict report does not list this method. NeoForge's patch here is an unqualified call to a
	 * method on {@code ItemStack} itself — an interface default from {@code IItemStackExtension}, which the merged
	 * class still implements — so it names nothing under {@code net/neoforged/} for a detector to notice.
	 */
	private static boolean askNeoForgeWhatAnItemsAttributesAre(ClassNode node) {
		if (!ITEM_STACK.equals(node.name)) return false;
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (!"forEachModifier".equals(method.name) || method.instructions == null) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof FieldInsnNode type) || type.getOpcode() != Opcodes.GETSTATIC
						|| !DATA_COMPONENTS.equals(type.owner) || !"ATTRIBUTE_MODIFIERS".equals(type.name)) {
					continue;
				}
				AbstractInsnNode empty = nextReal(type);
				AbstractInsnNode fetch = nextReal(empty);
				AbstractInsnNode cast = nextReal(fetch);
				// The exact vanilla shape and nothing else: getOrDefault(ATTRIBUTE_MODIFIERS, EMPTY) then a cast.
				if (!(empty instanceof FieldInsnNode e) || e.getOpcode() != Opcodes.GETSTATIC
						|| !ATTRIBUTE_MODIFIERS_TYPE.equals(e.owner) || !"EMPTY".equals(e.name)) {
					continue;
				}
				if (!(fetch instanceof MethodInsnNode f) || !"getOrDefault".equals(f.name)) continue;
				if (!(cast instanceof TypeInsnNode c) || c.getOpcode() != Opcodes.CHECKCAST
						|| !ATTRIBUTE_MODIFIERS_TYPE.equals(c.desc)) {
					continue;
				}
				AbstractInsnNode after = cast.getNext();
				method.instructions.insert(cast, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, ITEM_STACK,
						NEO_ATTRIBUTES, "()L" + ATTRIBUTE_MODIFIERS_TYPE + ";", false));
				for (AbstractInsnNode dead : new AbstractInsnNode[] { type, empty, fetch, cast }) {
					method.instructions.remove(dead);
				}
				insn = after == null ? method.instructions.getLast() : after;
				changed = true;
			}
		}
		if (changed) {
			ForbricLog.info("[Forbric/MergedBaseCompat] ItemStack.forEachModifier now asks NeoForge what an item's "
					+ "attributes are instead of reading the raw component — the merge took NeoForge's canGlide, which "
					+ "reads an attribute only NeoForge's ItemAttributeModifierEvent ever sets, and vanilla's reader, "
					+ "which never posts it. Elytra flight was the visible half of that");
		}
		return changed;
	}
	private static boolean attributesAlreadyComputed(ClassNode node) {
		if (!ITEM_STACK.equals(node.name)) return false;
		List<MethodNode> methods = node.methods.stream().filter(m -> "forEachModifier".equals(m.name)).toList();
		return !methods.isEmpty() && methods.stream().allMatch(m -> java.util.Arrays.stream(m.instructions.toArray()).anyMatch(i ->
				i instanceof MethodInsnNode call && node.name.equals(call.owner) && NEO_ATTRIBUTES.equals(call.name)
						&& ("()L" + ATTRIBUTE_MODIFIERS_TYPE + ";").equals(call.desc))
				&& java.util.Arrays.stream(m.instructions.toArray()).noneMatch(i -> i instanceof FieldInsnNode field
						&& DATA_COMPONENTS.equals(field.owner) && "ATTRIBUTE_MODIFIERS".equals(field.name)));
	}

	/** The next instruction that is not a label, line number or frame. */
	// ---------------------------------------------------------------------------------------------------------------
	// The legacy global_loot_modifiers.json index, seen by two managers with two ideas of what it is
	// ---------------------------------------------------------------------------------------------------------------

	static final String LOOT_MODIFIER_MANAGER_FORGE = ForeignType.LOOT_MODIFIER_MANAGER.internal(Ecosystem.FORGE);
	static final String LOOT_MODIFIER_MANAGER_NEO = ForeignType.LOOT_MODIFIER_MANAGER.internal(Ecosystem.NEOFORGE);
	static final String SIMPLE_JSON_LISTENER = "net/minecraft/server/packs/resources/SimpleJsonResourceReloadListener";
	static final String PREPARE = "prepare";
	static final String PREPARE_DESC = "(Lnet/minecraft/server/packs/resources/ResourceManager;Lnet/minecraft/util/profiling/ProfilerFiller;)Ljava/util/Map;";
	static final String KERNEL_LOOT_MODIFIERS = "net/forbric/kernel/runtime/KernelLootModifiers";
	static final String FEATURE_FLAGS = "net/minecraft/world/flag/FeatureFlags";
	static final String NEO_FEATURE_FLAG_LOADER = "net/neoforged/neoforge/common/util/flag/FeatureFlagLoader";
	static final String KERNEL_FEATURE_FLAGS = "net/forbric/kernel/runtime/KernelFeatureFlags";
	static final String LOAD_MODDED_FLAGS = "loadModdedFlags";
	static final String LOAD_MODDED_FLAGS_DESC = "(Lnet/minecraft/world/flag/FeatureFlagRegistry$Builder;)V";

	/**
	 * Sends {@code FeatureFlags.<clinit>}'s call to NeoForge's {@code FeatureFlagLoader.loadModdedFlags} to the kernel.
	 *
	 * <p>NeoForge reads each mod's declared flag file through {@code IModFile.getContents()}, and the kernel's mod
	 * files carry no jar contents, so that walk found nothing and a mod asking {@code FeatureFlags.REGISTRY} for
	 * its own flag died in its static initialiser. Same descriptor, same moment, owner swapped; the kernel helper
	 * reads the same file from the jar. Idempotent: an already-swapped call is left alone.
	 */
	private static boolean letModdedFeatureFlagsRegister(ClassNode node) {
		if (!FEATURE_FLAGS.equals(node.name)) return false;
		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) return false;
		int swapped = 0;
		for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					&& NEO_FEATURE_FLAG_LOADER.equals(call.owner) && LOAD_MODDED_FLAGS.equals(call.name)
					&& LOAD_MODDED_FLAGS_DESC.equals(call.desc)) {
				call.owner = KERNEL_FEATURE_FLAGS;
				swapped++;
			}
		}
		if (swapped == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] FeatureFlags now asks the kernel for NeoForge mods' declared feature flags — "
				+ "NeoForge's own loader walks jar contents the kernel's mod files do not carry, so those flags were never "
				+ "registered and a mod asking for its own died in its static initialiser");
		return true;
	}
	/**
	 * The vanilla atlas loader whose allocation the merge left gated on MinecraftForge's opt-in. Named for the
	 * anchor ledger only: the repair finds its target by the proof in {@link AtlasMipBoundsRepair}, never by name.
	 */
	static final String SPRITE_LOADER = "net/minecraft/client/renderer/texture/SpriteLoader";
	static final String SPRITE_SOURCE_LIST = "net/minecraft/client/renderer/texture/atlas/SpriteSourceList";
	private static final String ATLAS_PROBE = "net/forbric/kernel/interop/AtlasProbe";
	/** {@code -Dforbric.mipmapLowering=off} disables the allocation-boundary constraint check. */
	static final String MIPMAP_PROPERTY = "forbric.mipmapLowering";

	static boolean mipmapLoweringEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(MIPMAP_PROPERTY, "on"));
	}

	/**
	 * Bounds the selected mip level at the native allocation boundary. Configuration getters keep their real
	 * value and side effects; a level unsupported by the smallest image cannot be allocated regardless of policy.
	 * The dataflow proof derives the limit and chosen local from the actual branch and Stitcher consumer.
	 */
	private static boolean letTheAtlasLowerItsMipLevelLikeVanilla(ClassNode node) {
		if (!mipmapLoweringEnabled()) return false;
		return AtlasMipBoundsRepair.apply(node);
	}

	static final String INPUT_CONSTANTS = "com/mojang/blaze3d/platform/InputConstants";
	/** {@code -Dforbric.keyModifierSuffix=off} hands the whole value back to vanilla's parse, which throws on it. */
	static final String KEY_SUFFIX_PROPERTY = "forbric.keyModifierSuffix";

	static boolean keyModifierSuffixEnabled() {
		return !"off".equalsIgnoreCase(System.getProperty(KEY_SUFFIX_PROPERTY, "on"));
	}

	/**
	 * {@code InputConstants.getKey} must not be handed MinecraftForge's {@code ":MODIFIER"} suffix.
	 *
	 * <p>MinecraftForge extends a key binding with a modifier and WRITES it into options.txt as
	 * {@code key_key.jei.toggleOverlay:key.keyboard.o:CONTROL_OR_COMMAND}. Its own
	 * {@code Options.processOptionsKeysOnly} then reads that value and calls {@code InputConstants.getKey(value)}
	 * with the whole string BEFORE splitting the modifier off — and vanilla's {@code getKey} does
	 * {@code Integer.parseInt("o:CONTROL_OR_COMMAND")}. That is MinecraftForge's own code, unchanged by the merge:
	 * the same instruction order is in the forge-patched base, so this is not a merge artifact and switching it off
	 * does not restore anything.
	 *
	 * <p>What it costs is out of all proportion to one key: {@code Options.load} wraps the whole file in one
	 * try/catch, so a single modded binding with a modifier makes the client log "Failed to load options" and the
	 * player loses EVERY setting — video, controls, language, and the accessibility-onboarding flag, which then
	 * sits in front of the game on the next launch. JEI binds three of them by default.
	 *
	 * <p>The repair is the smallest thing that can be said: {@code name = name.split(":")[0]} at method entry. No
	 * key name in {@code Key.NAME_MAP} contains a colon, so a name without one is unchanged, and MinecraftForge's
	 * own modifier parse two instructions later still reads the suffix off the original value. Branch-free on
	 * purpose — this transformer writes with {@code ClassWriter(0)} and computes no frames.
	 */
	private static boolean dropTheKeyModifierSuffixBeforeParsingAKeyName(ClassNode node) {
		if (!INPUT_CONSTANTS.equals(node.name) || !keyModifierSuffixEnabled()) return false;
		MethodNode getKey = findMethod(node, "getKey", "(Ljava/lang/String;)Lcom/mojang/blaze3d/platform/InputConstants$Key;");
		if (getKey == null || getKey.instructions.size() == 0) return false;
		// Idempotent: the first instruction of a repaired method is the ALOAD 0 of this prologue followed by the
		// split. Re-running the pass over an already-written class must not stack a second copy.
		for (AbstractInsnNode insn = getKey.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call && "java/lang/String".equals(call.owner)
					&& "split".equals(call.name)) {
				return false;
			}
		}
		InsnList prologue = new InsnList();
		prologue.add(new VarInsnNode(Opcodes.ALOAD, 0));
		prologue.add(new LdcInsnNode(":"));
		prologue.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "split",
				"(Ljava/lang/String;)[Ljava/lang/String;", false));
		prologue.add(new InsnNode(Opcodes.ICONST_0));
		prologue.add(new InsnNode(Opcodes.AALOAD));
		prologue.add(new VarInsnNode(Opcodes.ASTORE, 0));
		getKey.instructions.insert(prologue);
		getKey.maxStack = Math.max(getKey.maxStack, 2);
		ForbricLog.info("[Forbric/MergedBaseCompat] InputConstants.getKey now drops MinecraftForge's \":MODIFIER\" "
				+ "suffix before parsing a key name — one modded binding with a modifier used to throw out of "
				+ "options.txt parsing, and Options.load wraps the WHOLE file, so the player lost every setting");
		return true;
	}

	static final String WITHOUT_INDEX = "withoutTheLegacyIndex";
	static final String WITHOUT_INDEX_DESC = "(Lnet/minecraft/server/packs/resources/ResourceManager;)Lnet/minecraft/server/packs/resources/ResourceManager;";

	/**
	 * MinecraftForge's loot-modifier manager reads {@code loot_modifiers/global_loot_modifiers.json} BY NAME as
	 * its list of enabled modifiers, then scans the directory and drops what the list does not name; NeoForge's
	 * has no list-file concept, scans the same directory with {@code IGlobalLootModifier.DIRECT_CODEC}, and logs
	 * {@code Couldn't parse data file '…global_loot_modifiers'} for every index it meets — two permanent ERROR
	 * lines on every tri-ecosystem boot (the MinecraftForge carrier ships one, mods ship another), which is what
	 * makes a genuinely broken loot modifier indistinguishable from the furniture.
	 *
	 * <p>Both managers' DIRECTORY scans now run over a view of the resource manager that hides
	 * {@code *&#47;loot_modifiers/global_loot_modifiers.json}; MinecraftForge's own by-name read of its index is on
	 * the original manager and untouched, so the one path that owns the file keeps it. NeoForge's manager has no
	 * {@code prepare} of its own, so one is synthesized ({@code super.prepare(withoutTheLegacyIndex(rm), p)});
	 * MinecraftForge's existing {@code prepare} gets the same wrap on the {@code aload_1} feeding its
	 * {@code super.prepare} call. Keyed on the {@code LOOT_MODIFIER_MANAGER} pair; each half stands down on its own.
	 */
	private static boolean hideTheLegacyLootModifierIndexFromTheDirectoryScan(ClassNode node) {
		if (LOOT_MODIFIER_MANAGER_NEO.equals(node.name)) return synthesizeNeoForgePrepare(node);
		if (LOOT_MODIFIER_MANAGER_FORGE.equals(node.name)) return wrapMinecraftForgePrepare(node);
		return false;
	}

	private static boolean synthesizeNeoForgePrepare(ClassNode node) {
		if (!SIMPLE_JSON_LISTENER.equals(node.superName)) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] %s no longer extends SimpleJsonResourceReloadListener — the legacy "
					+ "loot-modifier index is not hidden from its scan", node.name.replace('/', '.'));
			return false;
		}
		// Its own prepare now. That is the 1.21.1 shape: NeoForge's manager declares
		// prepare(ResourceManager, ProfilerFiller) as `aload_0; aload_1; aload_2; invokespecial
		// SimpleJsonResourceReloadListener.prepare`, so the index is still scanned — wrap the manager it hands
		// super rather than synthusing a second prepare (which would be a duplicate method and a VerifyError).
		if (findMethod(node, PREPARE, PREPARE_DESC) != null) return wrapMinecraftForgePrepare(node);
		MethodNode prepare = new MethodNode(Opcodes.ACC_PROTECTED, PREPARE, PREPARE_DESC, null, null);
		prepare.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		prepare.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		prepare.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_LOOT_MODIFIERS, WITHOUT_INDEX, WITHOUT_INDEX_DESC, false));
		prepare.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
		prepare.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, SIMPLE_JSON_LISTENER, PREPARE, PREPARE_DESC, false));
		prepare.instructions.add(new InsnNode(Opcodes.ARETURN));
		prepare.maxStack = 3;
		prepare.maxLocals = 3;
		node.methods.add(prepare);
		ForbricLog.info("[Forbric/MergedBaseCompat] NeoForge's LootModifierManager scans loot_modifiers/ without the legacy "
				+ "global_loot_modifiers.json index (applied at 1 site) — it has no list-file concept and logged a parse "
				+ "error for each one");
		return true;
	}

	private static boolean wrapMinecraftForgePrepare(ClassNode node) {
		MethodNode prepare = findMethod(node, PREPARE, PREPARE_DESC);
		if (prepare == null) return false;
		MethodInsnNode site = null;
		int sites = 0;
		for (AbstractInsnNode insn = prepare.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL && SIMPLE_JSON_LISTENER.equals(call.owner)
					&& PREPARE.equals(call.name) && PREPARE_DESC.equals(call.desc)) {
				sites++;
				site = call;
			}
			if (insn instanceof MethodInsnNode call && KERNEL_LOOT_MODIFIERS.equals(call.owner)) return false;    // second pass
		}
		if (sites != 1) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] %s.prepare calls super.prepare %d "
					+ "time(s), not once — its directory scan is not wrapped", node.name, sites);
			return false;
		}
		// aload_0; aload_1; aload_2; invokespecial — wrap the manager argument, the aload_1 two instructions back.
		AbstractInsnNode profiler = previousReal(site.getPrevious());
		AbstractInsnNode manager = previousReal(profiler.getPrevious());
		if (!(profiler instanceof VarInsnNode p) || p.var != 2 || !(manager instanceof VarInsnNode m) || m.var != 1) {
			ForbricLog.warn("[Forbric/MergedBaseCompat] %s.prepare feeds super.prepare in a "
					+ "shape that is not aload_1/aload_2 — its directory scan is not wrapped", node.name);
			return false;
		}
		prepare.instructions.insert(manager, new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_LOOT_MODIFIERS, WITHOUT_INDEX,
				WITHOUT_INDEX_DESC, false));
		ForbricLog.info("[Forbric/MergedBaseCompat] MinecraftForge's LootModifierManager scans loot_modifiers/ without the legacy "
				+ "index too (applied at 1 site) — it still reads its own index by name, on the original manager");
		return true;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// A pack.mcmeta overlay gated by a condition no evaluator here can judge
	// ---------------------------------------------------------------------------------------------------------------

	static final String OVERLAY_ENTRY = "net/minecraft/server/packs/OverlayMetadataSection$OverlayEntry";
	static final String LIST_CODEC_FOR_PACK_TYPE = "listCodecForPackType";
	static final String LIST_CODEC_DESC = "(Lnet/minecraft/server/packs/PackType;)Lcom/mojang/serialization/Codec;";
	static final String CONDITIONAL_OPS_NEO = "net/neoforged/neoforge/common/conditions/ConditionalOps";
	static final String DECODE_LIST_WITH_CONDITIONS = "decodeListWithElementConditions";
	static final String KERNEL_NEO_CONDITIONS_CLASS = "net/forbric/kernel/runtime/KernelNeoConditions";

	/**
	 * A data file gated by a condition the NeoForge evaluator cannot judge is IGNORED (the owning ecosystem's
	 * evaluator judges it afterwards — see {@code KernelNeoConditions}). A pack.mcmeta overlay entry has no
	 * afterwards: {@code Pack.readPackMetadata} unions both sections' overlays, so an ignored condition MOUNTS the
	 * directory. Measured on Terralith with {@code vanilla_stone_gen=false}: six placed-feature overrides under
	 * {@code enable.vanilla_stone_gen} went into the world anyway.
	 *
	 * <p>One stack-neutral insertion after {@code ConditionalOps.decodeListWithElementConditions} in
	 * {@code OverlayEntry.listCodecForPackType} — the funnel both the vanilla {@code overlays} and the
	 * {@code neoforge:overlays} section read through — wraps the list codec with
	 * {@code KernelNeoConditions.forOverlayEntries}, which makes the leniency answer a foreign type with a VETO for
	 * the duration of that decode. NeoForge's own decoder then drops the entry.
	 */
	private static boolean vetoUnjudgeableOverlayConditions(ClassNode node) {
		if (!OVERLAY_ENTRY.equals(node.name)) return false;
		MethodNode method = findMethod(node, LIST_CODEC_FOR_PACK_TYPE, LIST_CODEC_DESC);
		if (method == null) return false;
		MethodInsnNode site = null;
		int sites = 0;
		for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					&& CONDITIONAL_OPS_NEO.equals(call.owner) && DECODE_LIST_WITH_CONDITIONS.equals(call.name)
					&& CODEC_TO_CODEC.equals(call.desc)) {
				sites++;
				site = call;
			}
		}
		if (sites != 1) {
			if (sites > 1) {
				ForbricLog.warn("[Forbric/MergedBaseCompat] %s.%s reads its overlay list through %d conditional codecs, "
						+ "not one — not wrapped", OVERLAY_ENTRY, LIST_CODEC_FOR_PACK_TYPE, sites);
			}
			return false;
		}
		if (nextReal(site) instanceof MethodInsnNode already && KERNEL_NEO_CONDITIONS_CLASS.equals(already.owner)) {
			return false;    // already wrapped: idempotent
		}
		method.instructions.insert(site, new MethodInsnNode(Opcodes.INVOKESTATIC, KERNEL_NEO_CONDITIONS_CLASS,
				"forOverlayEntries", CODEC_TO_CODEC, false));
		ForbricLog.info("[Forbric/MergedBaseCompat] pack.mcmeta overlay entries gated by a condition no evaluator here can "
				+ "judge are now VETOED through NeoForge's own drop path (applied at 1 site) — ignoring the condition used "
				+ "to mount content a mod's own config had turned off");
		return true;
	}

	// ---------------------------------------------------------------------------------------------------------------
	// A javac switch map whose synthetic holder class the merge replaced
	// ---------------------------------------------------------------------------------------------------------------

	/** Inlines a missing compiler map only from its hash-verified native initializer and actual enum fields. */
	private boolean inlineTheSwitchMapTheMergeLost(ClassNode node) {
		return NativeMergeShapeRepair.production(node, classBytes).inlineLostSwitchMaps(node);
	}

	private static AbstractInsnNode nextReal(AbstractInsnNode cursor) {
		AbstractInsnNode next = cursor == null ? null : cursor.getNext();
		while (next != null && next.getOpcode() < 0) next = next.getNext();
		return next;
	}

	private static final String INTEGRATED_SERVER = "net/minecraft/client/server/IntegratedServer";
	private static final String TEARDOWN_PUBLISHED_STATE = "teardownPublishedState";
	private static final String FORBRIC_LOG = "net/forbric/kernel/util/ForbricLog";

	/**
	 * Stops a throw in {@code IntegratedServer.teardownPublishedState} from costing the world save.
	 *
	 * <p>{@code IntegratedServer.stopServer()} is two calls and a return:
	 *
	 * <pre>
	 *   0: aload_0; invokevirtual teardownPublishedState:()V
	 *   4: aload_0; invokespecial MinecraftServer.stopServer:()V
	 *   8: return
	 * </pre>
	 *
	 * <p>with no exception table. Everything durable happens in the SECOND call — {@code MinecraftServer
	 * .stopServer} is where "Saving players", {@code PlayerList.saveAll}, "Saving worlds" and the chunk flush
	 * live — so anything the first call throws takes the entire save with it. {@code MinecraftServer.runServer}
	 * catches it one frame up and logs "Exception stopping the server", which reads like a tidy-up problem.
	 *
	 * <p>It is not hypothetical. Measured on a real install: an Alt+F4 with a chat glyph still unbaked ran
	 * {@code teardownPublishedState -> updateCommandsAllowedForOtherPlayers -> LocalPlayer.refreshChatAbilities},
	 * which re-splits the chat log, which bakes a glyph, which asserts the render thread — on the server thread.
	 * The region files still reached disk because the chunk storage closes itself, but {@code level.dat} was an
	 * autosave old, so the player's position, inventory and the world clock were sixty seconds behind.
	 *
	 * <p>Not the kernel's damage: this ordering is byte-identical in the untouched MinecraftForge base and the
	 * untouched NeoForge base, so it is upstream shape. It is repaired here anyway because this is a base the
	 * kernel owns and the cost is a player's data.
	 *
	 * <p>The wrap is deliberately narrow — the try covers the teardown call and nothing else — and the order is
	 * left exactly as upstream wrote it. Reordering the two calls would also have saved first, but it would have
	 * moved when the LAN pinger stops and when the multiplayer scope flips, which is a behaviour change to buy
	 * something a two-instruction exception range already buys.
	 */
	private static boolean keepTheSaveOffTheTeardownsFailurePath(ClassNode node) {
		if (!INTEGRATED_SERVER.equals(node.name)) return false;
		MethodNode stop = findMethod(node, "stopServer", "()V");
		if (stop == null || stop.instructions == null || stop.instructions.size() == 0) return false;
		// An exception table here means a previous pass already wrapped it, or the shape is not the one read
		// above. Either way this pass has nothing it can safely say about the body.
		if (stop.tryCatchBlocks != null && !stop.tryCatchBlocks.isEmpty()) return false;

		MethodInsnNode teardown = null;
		for (AbstractInsnNode insn : stop.instructions) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
					&& TEARDOWN_PUBLISHED_STATE.equals(call.name) && "()V".equals(call.desc)) {
				teardown = call;
				break;
			}
		}
		if (teardown == null) return false;
		// The receiver push has to be inside the protected range too, or the handler would be entered with a
		// half-built stack. Only the `aload_0; invokevirtual` pair is a shape this pass understands.
		AbstractInsnNode receiver = previousReal(teardown.getPrevious());
		if (!(receiver instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD || load.var != 0) {
			return false;
		}
		// And the save must actually be downstream of it — wrapping a teardown that nothing follows would cost
		// the report without buying the save.
		if (!callsSuperStopServer(teardown)) return false;

		LabelNode start = new LabelNode();
		LabelNode end = new LabelNode();
		LabelNode handler = new LabelNode();
		LabelNode after = new LabelNode();
		stop.instructions.insertBefore(receiver, start);

		InsnList tail = new InsnList();
		tail.add(end);
		tail.add(new JumpInsnNode(Opcodes.GOTO, after));
		tail.add(handler);
		tail.add(new FrameNode(Opcodes.F_FULL, 1, new Object[] { node.name }, 1,
				new Object[] { "java/lang/Throwable" }));
		tail.add(new LdcInsnNode("[Forbric/Shutdown] the integrated server's published-state teardown threw on the "
				+ "way out - saving the world anyway. Upstream runs that teardown BEFORE MinecraftServer"
				+ ".stopServer, which is where players and worlds are written, so this used to end the process "
				+ "with level.dat still at the last autosave"));
		tail.add(new InsnNode(Opcodes.SWAP));
		tail.add(new MethodInsnNode(Opcodes.INVOKESTATIC, FORBRIC_LOG, "warn",
				"(Ljava/lang/String;Ljava/lang/Throwable;)V", false));
		tail.add(after);
		tail.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
		stop.instructions.insert(teardown, tail);

		stop.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, "java/lang/Throwable"));
		stop.maxStack = Math.max(stop.maxStack, 2);
		ForbricLog.info("[Forbric/MergedBaseCompat] IntegratedServer.stopServer now saves even if the published-state "
				+ "teardown throws — upstream runs the teardown first and unguarded, so one throw on the way out "
				+ "skipped the player and world save entirely");
		return true;
	}

	/** Whether the super call that performs the save still follows the teardown in this body. */
	private static boolean callsSuperStopServer(MethodInsnNode teardown) {
		for (AbstractInsnNode insn = teardown.getNext(); insn != null; insn = insn.getNext()) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL
					&& "stopServer".equals(call.name) && "()V".equals(call.desc)) {
				return true;
			}
		}
		return false;
	}

	private static boolean dropTheWindowTitlesLoaderBrand(ClassNode node) {
		if (!"net/minecraft/client/Minecraft".equals(node.name)) return false;
		MethodNode createTitle = findMethod(node, "createTitle", "()Ljava/lang/String;");
		if (createTitle == null) return false;

		for (AbstractInsnNode insn = createTitle.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof LdcInsnNode brand) || !LOADER_BRANDS.contains(brand.cst)) continue;
			AbstractInsnNode appendBrand = insn.getNext();
			if (!isStringBuilderAppend(appendBrand, "(Ljava/lang/String;)Ljava/lang/StringBuilder;")) continue;
			// The separator the brand arrives with: BIPUSH ' '; append(char). Without it the shape is not the one
			// this fixup was written for.
			AbstractInsnNode appendSpace = previousRealInsn(insn);
			AbstractInsnNode space = previousRealInsn(appendSpace);
			if (!isStringBuilderAppend(appendSpace, "(C)Ljava/lang/StringBuilder;")
					|| space == null || space.getOpcode() != Opcodes.BIPUSH
					|| ((org.objectweb.asm.tree.IntInsnNode) space).operand != ' ') {
				continue;
			}
			for (AbstractInsnNode dead : new AbstractInsnNode[] {space, appendSpace, insn, appendBrand}) {
				createTitle.instructions.remove(dead);
			}
			ForbricLog.info("[Forbric/MergedBaseCompat] took \"%s\" out of the window title — the merged base carries "
					+ "one loader's title patch, and this instance runs all three ecosystems", brand.cst);
			return true;
		}
		return false;
	}

	private static boolean isStringBuilderAppend(AbstractInsnNode insn, String desc) {
		return insn instanceof MethodInsnNode call && "java/lang/StringBuilder".equals(call.owner)
				&& "append".equals(call.name) && desc.equals(call.desc);
	}

	private static final java.util.Set<Object> LOADER_BRANDS = java.util.Set.of("NeoForge", "Forge", "Fabric");

	private static AbstractInsnNode previousRealInsn(AbstractInsnNode from) {
		if (from == null) return null;
		for (AbstractInsnNode insn = from.getPrevious(); insn != null; insn = insn.getPrevious()) {
			if (insn.getOpcode() >= 0) return insn;
		}
		return null;
	}

	private static MethodNode findMethod(ClassNode node, String name, String desc) {
		for (MethodNode method : node.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	/**
	 * A {@code val$}-prefixed field read whose name the class does not declare, but whose DESCRIPTOR exactly one
	 * declared field matches, is that same field under another name: the merge renamed the declaration and left
	 * the read behind. Measured on {@code CustomPacketPayload$1$forbricneo} — it declares {@code val$map} and
	 * {@code val$p_319839_} (both written by its constructor) while {@code codec()} still reads
	 * {@code val$idToType} and {@code val$fallback}. The first custom_payload encode throws NoSuchFieldError, the
	 * connection dies on join, and because the reference is baked into the merged base no kernel-side restart can
	 * clear it. Nothing in the class can resolve the stale names, so the declared field of the same exact type is
	 * the only candidate. Restricted to {@code val$} synthetic captured-local names, which javac only ever
	 * declares on the class that captures them, so an inherited field can never be renamed by mistake.
	 */
	private static boolean pointSelfReadsAtTheFieldsTheClassActuallyDeclares(ClassNode node) {
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (method.instructions == null) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof FieldInsnNode)) continue;
				int opcode = insn.getOpcode();
				if (opcode != Opcodes.GETFIELD && opcode != Opcodes.PUTFIELD) continue;
				FieldInsnNode field = (FieldInsnNode) insn;
				if (!field.owner.equals(node.name)) continue;
				if (!field.name.startsWith("val$")) continue;
				if (hasField(node, field.name, field.desc)) continue;
				String replacement = null;
				int candidates = 0;
				for (FieldNode declared : node.fields) {
					if (!declared.desc.equals(field.desc)) continue;
					candidates++;
					replacement = declared.name;
				}
				if (candidates != 1) continue;
				ForbricLog.warn("[" + node.name + "] " + method.name + method.desc + " reads " + field.name
						+ ":" + field.desc + ", which the class does not declare; the one declared field of that "
						+ "exact type is " + replacement + ", so it reads that instead");
				field.name = replacement;
				changed = true;
			}
		}
		return changed;
	}

	/**
	 * A {@code Holder.value()} whose result the very next cast treats as the bare type, while the merge has left it
	 * holding an {@code Optional}. Measured on 1.21.1: {@code CommonPlayerSpawnInfo.dimensionType()} hands
	 * {@code Level.<init>} a holder whose value is an {@code Optional}, so the {@code CHECKCAST DimensionType} that
	 * follows {@code Holder.value()} throws ClassCastException and entering any world dies as a network protocol
	 * error. Nothing at that call site can tell the two apart — both are objects — so the unwrap goes between
	 * them, where it costs one static call and is the identity for a value that was never wrapped. A cast to
	 * {@code Optional} itself is the caller asking for the wrapper, so that one is left alone.
	 */
	private static boolean unwrapOptionalHolderValues(ClassNode node) {
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (method.instructions == null) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode)) continue;
				MethodInsnNode call = (MethodInsnNode) insn;
				if (call.getOpcode() != Opcodes.INVOKEINTERFACE && call.getOpcode() != Opcodes.INVOKEVIRTUAL) continue;
				if (!"net/minecraft/core/Holder".equals(call.owner)) continue;
				if (!"value".equals(call.name) || !"()Ljava/lang/Object;".equals(call.desc)) continue;
				AbstractInsnNode next = call.getNext();
				while (next != null && next.getOpcode() < 0) next = next.getNext();
				if (!(next instanceof TypeInsnNode)) continue;
				if (next.getOpcode() != Opcodes.CHECKCAST) continue;
				String castTo = ((TypeInsnNode) next).desc;
				if ("java/util/Optional".equals(castTo)) continue;
				InsnList unwrap = new InsnList();
				unwrap.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
						"net/forbric/kernel/interop/OptionalHolder", "unwrap",
						"(Ljava/lang/Object;)Ljava/lang/Object;", false));
				method.instructions.insert(call, unwrap);
				// Debug, not warn: the staged base was built before this repair existed, so on both lines it fires
				// at ~266 sites and would put a fifth of the startup log in one repair's mouth. The ledger counts the
				// repair landing (claims()), and -Dforbric.debug brings the per-site detail back when the base is
				// restaged and someone needs to see what the merge still leaves wrapped.
				ForbricLog.debug("[" + node.name + "] " + method.name + method.desc + " reads a Holder and casts it to "
						+ castTo + " — the merge left the value wrapped in an Optional, so it is unwrapped first");
				changed = true;
			}
		}
		changed |= unwrapTheHoldersOwnValue(node);
		return changed;
	}


	/**
	 * A holder whose stored value is an Optional.
	 *
	 * <p>The merge splices two copies of a class together, and where the two pipelines disagreed about how a
	 * value is carried, one of them left it wrapped. A call-site repair cannot see every reader: a comparator
	 * key extractor or a lambda has no checkcast in the instruction stream the transformer walks, so the cast
	 * happens somewhere it never looks. Fixing the holder itself covers every reader at once, and
	 * {@link net.forbric.kernel.interop.OptionalHolder#unwrap(Object)} is the identity for anything that is not
	 * an Optional, so classes that carry their value bare are untouched.
	 */
	private static boolean unwrapTheHoldersOwnValue(ClassNode node) {
		if (!node.name.startsWith("net/minecraft/core/Holder$")) return false;
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (!"value".equals(method.name) || !"()Ljava/lang/Object;".equals(method.desc)) continue;
			if (method.instructions == null) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn.getOpcode() != Opcodes.ARETURN) continue;
				InsnList unwrap = new InsnList();
				unwrap.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
						"net/forbric/kernel/interop/OptionalHolder", "unwrap",
						"(Ljava/lang/Object;)Ljava/lang/Object;", false));
				method.instructions.insertBefore(insn, unwrap);
				changed = true;
			}
		}
		if (changed) {
			ForbricLog.warn("[" + node.name + "] value() hands back an Optional the merge left in the value field, so "
					+ "it now hands back the value itself — a cast inside a comparator or a lambda has no call site "
					+ "for the other repair to reach");
		}
		return changed;
	}


	/**
	 * Reports how much of an atlas the merge actually handed to the stitcher.
	 *
	 * <p>An atlas logged as {@code Created: 32x32} while its siblings carry their real extents has been
	 * stitched from almost nothing, and every model naming a sprite in it then reports a missing texture.
	 * The two counts separate the causes that look identical from outside: a source list that never parsed,
	 * and one that parsed but produced no suppliers.
	 */
	private static boolean reportWhatTheAtlasActuallyGot(ClassNode node) {
		if (!SPRITE_SOURCE_LIST.equals(node.name)) return false;
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (method.instructions == null) continue;
			boolean load = "load".equals(method.name)
					&& method.desc.startsWith("(Lnet/minecraft/server/packs/resources/ResourceManager;");
			boolean list = "list".equals(method.name)
					&& method.desc.equals("(Lnet/minecraft/server/packs/resources/ResourceManager;)Ljava/util/List;");
			if (!load && !list) continue;
			if (load) {
				// Head of load(): what the resource manager can see, before a single source is parsed.
				InsnList entry = new InsnList();
				entry.add(new VarInsnNode(Opcodes.ALOAD, 0));
				entry.add(new VarInsnNode(Opcodes.ALOAD, 1));
				entry.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ATLAS_PROBE, "loading",
						"(Ljava/lang/Object;Ljava/lang/Object;)V", false));
				method.instructions.insert(entry);
				changed = true;
			}
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn.getOpcode() != Opcodes.ARETURN) continue;
				InsnList probe = new InsnList();
				probe.add(new InsnNode(Opcodes.DUP));
				if (load) {
					probe.add(new VarInsnNode(Opcodes.ALOAD, 1));
					probe.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ATLAS_PROBE, "loaded",
							"(Ljava/lang/Object;Ljava/lang/Object;)V", false));
				} else {
					probe.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ATLAS_PROBE, "listed",
							"(Ljava/lang/Object;)V", false));
				}
				method.instructions.insertBefore(insn, probe);
				method.maxStack = Math.max(method.maxStack, 8);
				changed = true;
			}
		}
		return changed;
	}

	/**
	 * Reports what reached the stitcher, which is the stage after the atlas's suppliers have run.
	 *
	 * <p>An atlas that parses its sources and produces suppliers can still be stitched from nothing; without
	 * this count the two look identical from the {@code Created: 32x32} line alone.
	 */
	private static boolean reportWhatTheStitcherWasHanded(ClassNode node) {
		if (!SPRITE_LOADER.equals(node.name)) return false;
		MethodNode stitch = null;
		for (MethodNode method : node.methods) {
			if ("stitch".equals(method.name)
					&& method.desc.equals("(Ljava/util/List;ILjava/util/concurrent/Executor;)"
							+ "Lnet/minecraft/client/renderer/texture/SpriteLoader$Preparations;")) {
				stitch = method;
				break;
			}
		}
		if (stitch == null || stitch.instructions == null) return false;
		InsnList probe = new InsnList();
		probe.add(new VarInsnNode(Opcodes.ALOAD, 1));
		probe.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ATLAS_PROBE, "stitching",
				"(Ljava/lang/Object;)V", false));
		stitch.instructions.insert(probe);
		stitch.maxStack = Math.max(stitch.maxStack, 8);
		// The entry probe counts what went in; this one says what came back out. A stitcher handed five
		// hundred sprites that still returns a 32x32 atlas names itself rather than whatever called it.
		for (AbstractInsnNode insn = stitch.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.ARETURN) continue;
			InsnList after = new InsnList();
			after.add(new InsnNode(Opcodes.DUP));
			after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ATLAS_PROBE, "stitched",
					"(Ljava/lang/Object;)V", false));
			stitch.instructions.insertBefore(insn, after);
		}
		return true;
	}

	private static boolean hasField(ClassNode node, String name, String desc) {
		for (FieldNode field : node.fields) {
			if (field.name.equals(name) && field.desc.equals(desc)) return true;
		}
		return false;
	}
	private static boolean initializesStaticField(ClassNode node, String name, String desc) {
		for (MethodNode method : node.methods) {
			if (!method.name.equals("<clinit>") || !method.desc.equals("()V")) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC
						&& field.owner.equals(node.name) && field.name.equals(name) && field.desc.equals(desc)) {
					return true;
				}
			}
		}
		return false;
	}

	private static Handle repairLambdaHandle(ClassNode owner, Map<String, MethodNode> methods, MethodNode caller,
			InvokeDynamicInsnNode indy, Handle handle) {
		if (!owner.name.equals(handle.getOwner()) || !handle.getName().startsWith("lambda$")) return handle;

		MethodNode target = methods.get(handle.getName() + handle.getDesc());
		if (target == null) return handle;

		boolean methodStatic = (target.access & Opcodes.ACC_STATIC) != 0;
		boolean handleStatic = handle.getTag() == Opcodes.H_INVOKESTATIC;
		if (methodStatic == handleStatic) return handle;

		if (!methodStatic && handleStatic) {
			if (!capturesOwner(owner, indy.desc)) {
				if ((caller.access & Opcodes.ACC_STATIC) != 0 || !prependThisCapture(owner, caller, indy)) {
					return handle;
				}
			}
			ForbricLog.warn("[Forbric/MergedBaseCompat] repaired lambda bootstrap handle %s.%s%s "
					+ "from static to instance; invokedynamic is now %s",
					owner.name.replace('/', '.'), handle.getName(), handle.getDesc(), indy.desc);
			return new Handle(Opcodes.H_INVOKEVIRTUAL, handle.getOwner(), handle.getName(), handle.getDesc(), false);
		}

		ForbricLog.warn("[Forbric/MergedBaseCompat] repaired lambda bootstrap handle %s.%s%s from tag %d to %d",
				owner.name.replace('/', '.'), handle.getName(), handle.getDesc(), handle.getTag(), Opcodes.H_INVOKESTATIC);
		return new Handle(Opcodes.H_INVOKESTATIC, handle.getOwner(), handle.getName(), handle.getDesc(), false);
	}

	private static boolean capturesOwner(ClassNode owner, String invokedynamicDesc) {
		Type[] args = Type.getArgumentTypes(invokedynamicDesc);
		return args.length > 0 && args[0].getSort() == Type.OBJECT && owner.name.equals(args[0].getInternalName());
	}

	private static boolean prependThisCapture(ClassNode owner, MethodNode caller, InvokeDynamicInsnNode indy) {
		AbstractInsnNode insertionPoint = capturedArgsStart(indy);
		if (insertionPoint == null) return false;
		caller.instructions.insertBefore(insertionPoint, new VarInsnNode(Opcodes.ALOAD, 0));
		indy.desc = prependArgument(Type.getObjectType(owner.name), indy.desc);
		caller.maxStack = Math.max(caller.maxStack, caller.maxStack + 1);
		return true;
	}

	private static AbstractInsnNode capturedArgsStart(InvokeDynamicInsnNode indy) {
		Type[] args = Type.getArgumentTypes(indy.desc);
		if (args.length == 0) return indy;

		AbstractInsnNode cursor = indy.getPrevious();
		AbstractInsnNode first = null;
		for (int i = args.length - 1; i >= 0; i--) {
			cursor = previousReal(cursor);
			if (!isLocalLoadFor(args[i], cursor)) return null;
			first = cursor;
			cursor = cursor.getPrevious();
		}
		return first;
	}

	private static AbstractInsnNode previousReal(AbstractInsnNode cursor) {
		while (cursor != null && cursor.getOpcode() < 0) {
			cursor = cursor.getPrevious();
		}
		return cursor;
	}

	private static boolean isLocalLoadFor(Type type, AbstractInsnNode insn) {
		return insn instanceof VarInsnNode var && var.getOpcode() == loadOpcode(type);
	}

	private static int loadOpcode(Type type) {
		return switch (type.getSort()) {
			case Type.LONG -> Opcodes.LLOAD;
			case Type.FLOAT -> Opcodes.FLOAD;
			case Type.DOUBLE -> Opcodes.DLOAD;
			case Type.ARRAY, Type.OBJECT -> Opcodes.ALOAD;
			default -> Opcodes.ILOAD;
		};
	}

	private static String prependArgument(Type argument, String methodDesc) {
		Type[] oldArgs = Type.getArgumentTypes(methodDesc);
		Type[] newArgs = new Type[oldArgs.length + 1];
		newArgs[0] = argument;
		System.arraycopy(oldArgs, 0, newArgs, 1, oldArgs.length);
		return Type.getMethodDescriptor(Type.getReturnType(methodDesc), newArgs);
	}

	private static final String GUI_RENDERER = "net/minecraft/client/gui/render/GuiRenderer";
	private static final String PIP_RENDERERS = "pictureInPictureRenderers";
	private static final String PIP_POOLS = "pictureInPictureRendererPools";
	private static final String PIP_PREPARE = "preparePictureInPictureState";
	private static final String PIP_BUILDER_OWNER = "net/forbric/kernel/runtime/KernelForgePipRenderers";
	private static final String PIP_BRIDGE = "forbric$prepareOrphanedPip";

	/**
	 * Makes a picture-in-picture renderer registered the VANILLA way draw again, by giving NeoForge's pooled lookup
	 * a fallback to the map the merge orphaned.
	 *
	 * <p>{@code GuiRenderer} ends up with BOTH ecosystems' versions of the same job:
	 *
	 * <ul>
	 *   <li>{@code preparePictureInPictureState(T, int)} — vanilla's. Reads {@code pictureInPictureRenderers}, a
	 *       {@code Class -> PictureInPictureRenderer} map, and calls {@code prepare} on the one it finds. <b>Nothing
	 *       calls it.</b></li>
	 *   <li>{@code preparePictureInPictureState(T, int, boolean)} — NeoForge's, and the one {@code render()} calls.
	 *       Reads {@code pictureInPictureRendererPools} instead, and returns false for a state class with no pool.</li>
	 * </ul>
	 *
	 * <p>Every guest mod registers into the first map, because that is the only one vanilla has: Xaero's Minimap puts
	 * its {@code MinimapPipRenderer} there, malilib its block-state element renderer. Both then draw nothing at all —
	 * no exception, no log, the element is simply absent. Chasing it from the symptom is brutal, because every link
	 * before this one is intact: the mixins apply, the hooks are called every frame, the mod's own state is live. The
	 * lookup misses one map over.
	 *
	 * <p>So the null-pool branch now falls through to the orphaned map instead of returning false. Guest renderers get
	 * exactly vanilla's contract — one instance per state class, {@code prepare} called directly — and NeoForge's
	 * pooled renderers are untouched, which matters: a pool CLOSES the renderers a frame did not use, so handing a
	 * guest's single long-lived instance to one would free its GL target out from under it.
	 *
	 * <p>The bridge method is synthesized from the descriptors of the orphaned overload itself rather than from
	 * hard-coded names, so it stays correct if the merge shifts.
	 */
	private static boolean bridgeOrphanedPipRenderers(ClassNode node) {
		if (!GUI_RENDERER.equals(node.name)) return false;
		if (findField(node, PIP_RENDERERS) == null || findField(node, PIP_POOLS) == null) return false;
		if (findMethodByName(node, PIP_BRIDGE) != null) return false;

		MethodNode orphaned = null;
		MethodNode live = null;
		for (MethodNode method : node.methods) {
			if (!PIP_PREPARE.equals(method.name)) continue;
			if (Type.getReturnType(method.desc).getSort() == Type.BOOLEAN) live = method; else orphaned = method;
		}
		if (orphaned == null || live == null) return false;

		// One source for the state type: the CALL SITE's. Deriving the bridge's descriptor from the orphaned overload
		// instead would let the two drift apart if a future merge narrows one of them, and the only symptom would be a
		// NoSuchMethodError on the first frame that actually reaches an orphaned renderer.
		String stateDesc = Type.getArgumentTypes(live.desc)[0].getDescriptor();
		MethodNode bridge = buildPipBridge(node, orphaned, stateDesc);
		if (bridge == null || !redirectMissingPoolToBridge(node, live, stateDesc)) return false;

		node.methods.add(bridge);
		boolean filled = fillOrphanedPipMap(node, findField(node, PIP_RENDERERS));
		ForbricLog.warn("[Forbric/MergedBaseCompat] gave GuiRenderer's pooled picture-in-picture lookup a fallback to "
				+ "the orphaned vanilla map — NeoForge won preparePictureInPictureState, so every guest-registered "
				+ "GUI element (Xaero's minimap, malilib's overlays) was registered where nothing reads%s",
				filled ? ", and gave that map its only writer" : "");
		return true;
	}

	/**
	 * Assigns the orphaned map in {@code GuiRenderer.<init>}, from MinecraftForge's registration event.
	 *
	 * <p>The field is declared, read in one place, and <b>written nowhere</b>: NeoForge's constructor won the byte
	 * merge and fills its pooled map instead, so vanilla's plain one stays null. That is two failures in one. A
	 * MinecraftForge mod's picture-in-picture renderer has nothing to register into, because the event that would
	 * have filled this map is posted by nobody; and the fallback above reads the map WITHOUT a null check, so the
	 * first frame reaching a state class with no pool would throw inside the game's own render loop.
	 *
	 * <p>Appended before each RETURN of the constructor, which is where a final field may still be assigned.
	 */
	private static boolean fillOrphanedPipMap(ClassNode node, FieldNode renderers) {
		if (renderers == null) return false;
		MethodNode init = null;
		for (MethodNode method : node.methods) {
			if ("<init>".equals(method.name)) init = method;
		}
		if (init == null) return false;
		for (AbstractInsnNode insn : init.instructions.toArray()) {
			if (insn instanceof MethodInsnNode call && PIP_BUILDER_OWNER.equals(call.owner)) return false;
		}
		int listSlot = -1;
		int slot = 1;
		for (Type argument : Type.getArgumentTypes(init.desc)) {
			if ("Ljava/util/List;".equals(argument.getDescriptor())) listSlot = slot;
			slot += argument.getSize();
		}
		if (listSlot < 0) return false;
		// Both constructors erase to the same descriptor. Guest mixins can append ordinary renderers
		// to NeoForge's registration list, so filter only the pool's input and retain the original list.
		for (AbstractInsnNode insn : init.instructions.toArray()) {
			if (insn instanceof MethodInsnNode call && "createPools".equals(call.name)
					&& "net/neoforged/neoforge/client/gui/PictureInPictureRendererPool".equals(call.owner)
					&& "(Ljava/util/List;)Ljava/util/Map;".equals(call.desc)) {
				init.instructions.insertBefore(call, new MethodInsnNode(Opcodes.INVOKESTATIC, PIP_BUILDER_OWNER,
						"poolRegistrations", "(Ljava/util/List;)Ljava/util/List;", false));
			}
		}

		// Vanilla fills the map from ImmutableMap.builder(), the one point in this constructor a guest can hook: Create
		// wraps it to add its renderers, SuperMartijn642's core lib injects before it to swap the renderer list, others
		// modify or redirect it. NeoForge's constructor has no builder at all, so every such injector bound nothing. The
		// map is built in vanilla's shape: the builder is made where a guest expects it, after the list is final, and the
		// list's renderers and MinecraftForge's registrations are added to whatever builder the guests' injectors hand
		// back. One injection point serves every injector form, and the kernel writes no adapter for any of them.
		int builder = init.maxLocals;
		int appended = 0;
		for (AbstractInsnNode insn : init.instructions.toArray()) {
			if (insn.getOpcode() != Opcodes.RETURN) continue;
			InsnList assign = new InsnList();
			LabelNode live = new LabelNode(), end = new LabelNode();
			assign.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/google/common/collect/ImmutableMap", "builder",
					"()Lcom/google/common/collect/ImmutableMap$Builder;", false));
			assign.add(new VarInsnNode(Opcodes.ASTORE, builder));
			assign.add(live);
			assign.add(new VarInsnNode(Opcodes.ALOAD, 0));
			assign.add(new VarInsnNode(Opcodes.ALOAD, builder));
			assign.add(new VarInsnNode(Opcodes.ALOAD, listSlot));
			assign.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PIP_BUILDER_OWNER, "build", "(Ljava/util/List;)Ljava/util/Map;",
					false));
			assign.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PIP_BUILDER_OWNER, "complete",
					"(Lcom/google/common/collect/ImmutableMap$Builder;Ljava/util/Map;)Ljava/util/Map;", false));
			assign.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, renderers.name, renderers.desc));
			assign.add(end);
			init.instructions.insertBefore(insn, assign);
			if (init.localVariables != null) init.localVariables.add(new LocalVariableNode("builder",
					"Lcom/google/common/collect/ImmutableMap$Builder;", null, live, end, builder));
			appended++;
		}
		if (appended == 0) return false;
		init.maxLocals = builder + 1;
		init.maxStack = Math.max(init.maxStack, 3);
		for (MethodNode method : node.methods) {
			if (!"close".equals(method.name) || !"()V".equals(method.desc)) continue;
			for (AbstractInsnNode insn : method.instructions.toArray()) {
				if (insn.getOpcode() != Opcodes.RETURN) continue;
				InsnList close = new InsnList();
				close.add(new VarInsnNode(Opcodes.ALOAD, 0));
				close.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, renderers.name, renderers.desc));
				close.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PIP_BUILDER_OWNER, "close", "(Ljava/util/Map;)V", false));
				method.instructions.insertBefore(insn, close);
			}
			method.maxStack = Math.max(method.maxStack, 1);
		}
		return true;
	}

	/**
	 * Builds {@code boolean forbric$prepareOrphanedPip(state, i)} — vanilla's lookup, with a boolean saying whether
	 * it found anything. Every field and call is cloned out of the orphaned overload, so nothing here is spelled twice;
	 * {@code stateDesc} comes from the CALL SITE so the two cannot disagree.
	 */
	private static MethodNode buildPipBridge(ClassNode node, MethodNode orphaned, String stateDesc) {
		FieldInsnNode renderers = null;
		FieldInsnNode renderState = null;
		FieldInsnNode dispatcher = null;
		TypeInsnNode rendererCast = null;
		MethodInsnNode mapGet = null;
		MethodInsnNode prepare = null;

		for (AbstractInsnNode insn = orphaned.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD) {
				if (PIP_RENDERERS.equals(field.name)) renderers = field;
				else if (renderState == null) renderState = field;
				else if (dispatcher == null) dispatcher = field;
			} else if (insn instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST) {
				rendererCast = cast;
			} else if (insn instanceof MethodInsnNode call) {
				if ("get".equals(call.name)) mapGet = call;
				else if ("prepare".equals(call.name)) prepare = call;
			}
		}
		if (renderers == null || renderState == null || dispatcher == null
				|| rendererCast == null || mapGet == null || prepare == null) {
			ForbricLog.debug("[Forbric/MergedBaseCompat] GuiRenderer's orphaned pip overload has an unexpected shape "
					+ "— leaving the pooled lookup alone");
			return null;
		}

		MethodNode bridge = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC,
				PIP_BRIDGE, "(" + stateDesc + "I)Z", null, null);
		LabelNode miss = new LabelNode();
		InsnList code = bridge.instructions;

		code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		code.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, renderers.name, renderers.desc));
		code.add(new VarInsnNode(Opcodes.ALOAD, 1));
		// Object.getClass rather than the interface's, so this holds however the state type is declared.
		code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;",
				false));
		code.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, mapGet.owner, mapGet.name, mapGet.desc, true));
		code.add(new TypeInsnNode(Opcodes.CHECKCAST, rendererCast.desc));
		code.add(new VarInsnNode(Opcodes.ASTORE, 3));
		code.add(new VarInsnNode(Opcodes.ALOAD, 3));
		code.add(new JumpInsnNode(Opcodes.IFNULL, miss));

		code.add(new VarInsnNode(Opcodes.ALOAD, 3));
		code.add(new VarInsnNode(Opcodes.ALOAD, 1));
		code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		code.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, renderState.name, renderState.desc));
		code.add(new VarInsnNode(Opcodes.ALOAD, 0));
		code.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, dispatcher.name, dispatcher.desc));
		code.add(new VarInsnNode(Opcodes.ILOAD, 2));
		code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, prepare.owner, prepare.name, prepare.desc, false));
		code.add(new InsnNode(Opcodes.ICONST_1));
		code.add(new InsnNode(Opcodes.IRETURN));

		code.add(miss);
		// Both paths reach here with slot 3 holding the (null) renderer, so the frame simply appends it.
		code.add(new FrameNode(Opcodes.F_APPEND, 1, new Object[] {rendererCast.desc}, 0, null));
		code.add(new InsnNode(Opcodes.ICONST_0));
		code.add(new InsnNode(Opcodes.IRETURN));

		bridge.maxStack = 5;
		bridge.maxLocals = 4;
		return bridge;
	}

	/** Rewrites the live overload's "no pool for this state class" early return into a call to the bridge. */
	private static boolean redirectMissingPoolToBridge(ClassNode node, MethodNode live, String stateDesc) {
		for (AbstractInsnNode insn = live.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.GETFIELD
					|| !PIP_POOLS.equals(field.name)) {
				continue;
			}

			AbstractInsnNode jump = insn;
			while (jump != null && !(jump instanceof JumpInsnNode)) jump = jump.getNext();
			if (jump == null || jump.getOpcode() != Opcodes.IFNONNULL) break;

			AbstractInsnNode falsy = jump.getNext();
			while (falsy != null && falsy.getOpcode() == -1) falsy = falsy.getNext();   // labels / line numbers
			if (falsy == null || falsy.getOpcode() != Opcodes.ICONST_0) break;

			AbstractInsnNode ret = falsy.getNext();
			while (ret != null && ret.getOpcode() == -1) ret = ret.getNext();
			if (ret == null || ret.getOpcode() != Opcodes.IRETURN) break;

			InsnList call = new InsnList();
			call.add(new VarInsnNode(Opcodes.ALOAD, 0));
			call.add(new VarInsnNode(Opcodes.ALOAD, 1));
			call.add(new VarInsnNode(Opcodes.ILOAD, 2));
			call.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, node.name, PIP_BRIDGE, "(" + stateDesc + "I)Z", false));
			live.instructions.insertBefore(falsy, call);
			live.instructions.remove(falsy);
			live.maxStack = Math.max(live.maxStack, 3);
			return true;
		}

		ForbricLog.debug("[Forbric/MergedBaseCompat] GuiRenderer's pooled pip lookup has an unexpected shape "
				+ "— leaving it alone");
		return false;
	}

	private static FieldNode findField(ClassNode node, String name) {
		if (node.fields == null) return null;
		for (FieldNode field : node.fields) {
			if (field.name.equals(name)) return field;
		}
		return null;
	}

	/** First method with this name, whatever its descriptor — distinct from {@link #findMethod(ClassNode,String,String)}. */
	private static MethodNode findMethodByName(ClassNode node, String name) {
		for (MethodNode method : node.methods) {
			if (method.name.equals(name)) return method;
		}
		return null;
	}
	/**
	 * Sends the burn-time question through the kernel so both ecosystems answer it.
	 *
	 * <p>The merged {@code FuelValues.burnDuration} calls MinecraftForge's {@code getItemBurnTime} and nothing
	 * else, so NeoForge's {@code FurnaceFuelBurnTimeEvent} is never posted — measured, and {@code balm} in the
	 * test pack subscribes to it. This is the reverse of every bridge in this tree, where NeoForge won and
	 * MinecraftForge is re-emitted, and it cannot be fixed by a listener: NeoForge's side is a static call, not
	 * something to subscribe to.
	 *
	 * <p>NeoForge's hook needs the {@code FuelValues} instance, which MinecraftForge's three-argument shape does
	 * not carry, so the receiver is pushed before the call and the descriptor widened. Only in INSTANCE methods:
	 * in a static one, slot 0 is the first parameter and pushing it would hand NeoForge an ItemStack typed as a
	 * FuelValues.
	 */
	private static boolean letBothEcosystemsSetBurnTime(ClassNode node) {
		if (!FUEL_VALUES.equals(node.name)) return false;
		int redirected = 0;
		for (MethodNode method : node.methods) {
			if ((method.access & Opcodes.ACC_STATIC) != 0) continue;
			if (method.instructions == null) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
						|| !"net/minecraftforge/event/ForgeEventFactory".equals(call.owner)
						|| !"getItemBurnTime".equals(call.name)
						|| !FORGE_BURN_TIME_DESC.equals(call.desc)) {
					continue;
				}
				method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
				call.owner = KERNEL_FUEL_VALUES;
				call.name = "burnDuration";
				call.desc = KERNEL_BURN_TIME_DESC;
				method.maxStack = Math.max(method.maxStack, 5);
				redirected++;
			}
		}
		if (redirected == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] FuelValues now asks both ecosystems how long something burns "
				+ "(%d call site(s)) — the merge kept only MinecraftForge's hook, so NeoForge's "
				+ "FurnaceFuelBurnTimeEvent was posted nowhere", redirected);
		return true;
	}

	/**
	 * Routes the spawner call to the kernel before SpawnerFinalizeInjector adds its proven ValueInput.
	 *
	 * <p>Both ecosystems patched {@code BaseSpawner.serverTick}, NeoForge's body won, and
	 * {@code onFinalizeSpawnSpawner} is therefore called from nowhere — while {@code collective}, in the test
	 * pack, subscribes to the event it posts. Putting MinecraftForge's own instruction run back would mean
	 * splicing it into a body with NeoForge's local numbering, which is the three-way merge this tree does not
	 * have. This first exchange preserves the descriptor. The following injector adds the actual ValueInput
	 * from the entity-loading data flow; without it, the legacy entry reports the missing input rather than
	 * inventing a null Forge argument or pretending an already-finalized mob can be changed retroactively.
	 *
	 * <p>A method that already calls MinecraftForge's own finalize hook is left alone: the kernel entry would post
	 * that event a second time. SpawnerFinalizeInjector reports such a caller.
	 */
	private static boolean letMinecraftForgeSeeSpawnerMobs(ClassNode node) {
		if (!BASE_SPAWNER.equals(node.name)) return false;
		int redirected = 0;
		for (MethodNode method : node.methods) {
			if (method.instructions == null || SpawnerFinalizeInjector.carriesForgeFinalize(method)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
						|| !NEO_EVENT_HOOKS.equals(call.owner)
						|| !"finalizeMobSpawnSpawner".equals(call.name)
						|| !(SpawnerFinalizeInjector.OLD_DESC.equals(call.desc)
								|| SpawnerFinalizeInjector.OLD_DESC_LEGACY.equals(call.desc))) {
					continue;
				}
				call.owner = KERNEL_SPAWNER_FINALIZE;
				redirected++;
			}
		}
		if (redirected == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] BaseSpawner finalization routed through the kernel "
				+ "(%d call site(s)); the input injector supplies the Forge event's actual ValueInput", redirected);
		return true;
	}

	/**
	 * Sends every pack-repository population through the kernel, so MinecraftForge is asked for finders too.
	 *
	 * <p>Four call sites, in two client screens and two {@code ServerPacksSource} factories, and no single class
	 * to anchor on — hence a scanned claim rather than a fixed one. MinecraftForge's own call site is gone from
	 * all of them and NeoForge's survived, so a Forge-family mod contributing a data pack is never asked.
	 */
	private static boolean letMinecraftForgeAddPackFinders(ClassNode node) {
		// Not the redirect TARGET itself. Its whole body is a call to the method being redirected, so rewriting
		// that call points it at itself: the first pack repository built recurses until the stack ends, and the
		// server never reaches Done. A scanned repair with no fixed anchor has to say what it is not allowed to
		// touch, because nothing else will.
		if (KERNEL_PACK_FINDERS.equals(node.name)) return false;
		int redirected = 0;
		for (MethodNode method : node.methods) {
			if (method.instructions == null) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
						|| !NEO_RESOURCE_PACK_LOADER.equals(call.owner)
						|| !"populatePackRepository".equals(call.name)) {
					continue;
				}
				call.owner = KERNEL_PACK_FINDERS;
				redirected++;
			}
		}
		if (redirected == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] %s now populates its pack repository through the kernel "
				+ "(%d call site(s)) — the merge kept only NeoForge's, so MinecraftForge mods were never asked "
				+ "for pack finders", node.name, redirected);
		return true;
	}


	/**
	 * Restores the assignment to MappedRegistry.KNOWN that the byte merge dropped.
	 *
	 * <p>Measured with javap -c: 26.2's &lt;clinit&gt; is
	 * {@code putstatic LOGGER; putstatic MARKER; new LinkedHashSet; putstatic KNOWN; return} and 1.21.1's is
	 * {@code putstatic LOGGER; return}. The field and both readers survived; the initialiser did not, so KNOWN is
	 * null for the life of the process and the first registration through
	 * net.minecraftforge.registries.NamespacedWrapper.register throws in markKnown.
	 *
	 * <p>LinkedHashSet, not HashSet: 26.2 uses it, and the order registrations arrive in is the order something may
	 * later report -- a HashSet would be a silent behavioural difference. Prepended so it runs first.
	 */
	static boolean restoreTheRegistriesKnownSetInitialiser(ClassNode node) {
		if (!"net/minecraft/core/MappedRegistry".equals(node.name)) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"<clinit>".equals(method.name) || !"()V".equals(method.desc)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC
						&& "net/minecraft/core/MappedRegistry".equals(put.owner) && "KNOWN".equals(put.name)) {
					return false;
				}
			}
			InsnList build = new InsnList();
			build.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "java/util/LinkedHashSet"));
			build.add(new InsnNode(Opcodes.DUP));
			build.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
					"java/util/LinkedHashSet", "<init>", "()V", false));
			build.add(new FieldInsnNode(Opcodes.PUTSTATIC, "net/minecraft/core/MappedRegistry", "KNOWN",
					"Ljava/util/Set;"));
			method.instructions.insert(build);
			ForbricLog.info("[Forbric/MergedBaseCompat] " + node.name.replace('/', '.')
					+ " gets its KNOWN set assigned again -- the merged clinit had the field and both readers but "
					+ "not the initialiser, so every registration threw NullPointerException in markKnown");
			return true;
		}
		return false;
	}

	/**
	 * Retargets ForgeHooks.gatherItemComponents' single invokestatic from ForgeEventFactory to the gate.
	 *
	 * <p>One owner swap, instruction count unchanged, so no StackMapTable is needed -- which is why this shape was
	 * chosen: the kernel never writes one, because COMPUTE_FRAMES cannot run while a class is being defined.
	 */
	static boolean routeItemComponentsThroughTheGate(ClassNode node) {
		if (!"net/minecraftforge/common/ForgeHooks".equals(node.name)) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"gatherItemComponents".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)) continue;
				if (call.getOpcode() != Opcodes.INVOKESTATIC) continue;
				if (!"net/minecraftforge/event/ForgeEventFactory".equals(call.owner)) continue;
				if (!"gatherItemComponentsEvent".equals(call.name)) continue;
				call.owner = "net/forbric/kernel/runtime/ForbricItemComponentGate";
				ForbricLog.info("[Forbric/MergedBaseCompat] ForgeHooks.gatherItemComponents goes through the gate -- "
						+ "Foods builds an ItemStack during Bootstrap, which reached ForgeEventFactory before FML "
						+ "existed and ended the boot on a null loadingModList");
				return true;
			}
		}
		return false;
	}

	/**
	 * Retargets ForgeVersion.&lt;clinit&gt;'s JarVersionLookupHandler.getInfo(Class) call to the gate.
	 *
	 * <p>One owner swap, instruction count unchanged, no StackMapTable needed. See
	 * net.forbric.kernel.runtime.ForbricJarVersionGate for why the branch must live in Java.
	 */
	static boolean answerTheForgeVersionForgeCannotRead(ClassNode node) {
		// The whole net/minecraftforge/versions/ family reads its version the same way out of the same manifest:
		// ForgeVersion, MCPVersion and their siblings each call JarVersionLookupHandler.getInfo and each throws
		// "invalid environment" when the attribute is absent. Fixing them one class at a time costs one launch
		// per class; the package prefix covers all of them at once, and a class in that package that does NOT
		// make this call simply never matches the instruction below.
		if (!node.name.startsWith("net/minecraftforge/versions/")) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"<clinit>".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)) continue;
				if (call.getOpcode() != Opcodes.INVOKESTATIC) continue;
				if (!"net/minecraftforge/fml/loading/JarVersionLookupHandler".equals(call.owner)) continue;
				if (!"getInfo".equals(call.name)) continue;
				if (!"(Ljava/lang/Class;)Lnet/minecraftforge/fml/loading/JarVersionLookupHandler$Info;".equals(call.desc)) continue;
				call.owner = "net/forbric/kernel/runtime/ForbricJarVersionGate";
				ForbricLog.info("[Forbric/MergedBaseCompat] ForgeVersion reads its version through the gate -- the "
						+ "merged base manifest carries no Implementation-Version, so the direct lookup threw "
						+ "'invalid environment' and ended the boot");
				return true;
			}
		}
		return false;
	}

	/**
	 * Gives Forge server events the no-arg constructor EventListenerHelper probes them with.
	 *
	 * <p>computeListenerList (1.21.1 interop, javap -c) takes one of two paths: a concrete class with flag == false goes
	 * to {@code eventClass.getConstructor()} with an EMPTY Class[] and then {@code newInstance().getListenerList()}.
	 * Nothing in the chain provides that constructor:
	 *
	 * <pre>
	 *   Event()                                 yes
	 *   ServerLifecycleEvent(MinecraftServer)   no no-arg
	 *   ServerStartingEvent(MinecraftServer)    no no-arg
	 * </pre>
	 *
	 * so TagConventionMigrationHelper's registration of a ServerStartingEvent listener ends the boot.
	 *
	 * <p>TWO constructors, not one: a synthetic ServerStartingEvent()V cannot chain to a super() that does not exist,
	 * so ServerLifecycleEvent()V is added first, chaining to Event()V, and ServerStartingEvent()V chains to that. The
	 * alternative -- one constructor calling super((MinecraftServer) null) -- would RUN the real one during a probe
	 * whose instance is discarded, and anything it does with the server would happen for no reason.
	 *
	 * <p>The instance the probe builds is thrown away (offsets 62-70 keep only its ListenerList), so a null {@code
	 * server} field on it is never observed.
	 *
	 * <p>SELF-GATING: fires only when the class's superclass is ServerLifecycleEvent. On 26.2 ServerStartingEvent is a
	 * final Record implementing the interface instead, so this cannot fire there.
	 */
	/**
	 * Makes a MinecraftForge dispatch target's own class public, because the event bus delivers through a class it
	 * compiles in a loader of its own.
	 *
	 * <p>MEASURED, 1.21.1, first launch in which ForgeMod actually constructed: every one of the 90 RegisterEvent
	 * deliveries failed with
	 * {@code IllegalAccessError: failed to access class net.minecraftforge.registries.DeferredRegister$EventDispatcher
	 * from class net.minecraftforge.registries.__EventDispatcher_handleEvent_RegisterEvent}, whose stack shows the
	 * generated class living in {@code net.minecraftforge.eventbus.ClassLoaderFactory$ASMClassLoader} while the
	 * dispatcher lives in the game loader. A class that is package-private is only reachable from its own runtime
	 * package, and a runtime package is (name, loader) — so on Forge's own loader this works and here it cannot.
	 *
	 * <p>javap on the carrier: {@code class net.minecraftforge.registries.DeferredRegister$EventDispatcher} with
	 * {@code public void handleEvent(RegisterEvent)} and {@code public void createRegistry(NewRegistryEvent)}. Only
	 * the CLASS is hidden; the methods already want to be called. Widening the class adds no access that the
	 * methods did not already declare, and nothing in this tree calls that class except the generated handler.
	 */
	/**
	 * Gives every defaulted registry the merge widened to {@code Registry} a second field of the type it is
	 * <b>actually</b> stored as.
	 *
	 * <p>The merge types {@code BuiltInRegistries.LOOT_NUMBER_PROVIDER_TYPE} and its eleven siblings as
	 * {@code net.minecraft.core.Registry}, because one family's patched sources declare them that way. Their own
	 * {@code <clinit>} stores the result of {@code registerDefaulted(...)}, whose descriptor returns
	 * {@code DefaultedRegistry} — so the widest legal declaration and the narrowest actual value disagree, and a mod
	 * compiled against the narrower one cannot resolve the field: the JVM resolves a field by NAME AND DESCRIPTOR.
	 * Measured with fabric-api installed: {@code NoSuchFieldError: … BuiltInRegistries does not have member field
	 * 'net.minecraft.core.DefaultedRegistry LOOT_NUMBER_PROVIDER_TYPE'} out of fabric's {@code VariantCodecs}, thrown
	 * from {@code ItemVariant.<clinit>} while {@code Items} was still bootstrapping — i.e. the client died at
	 * Bootstrap, not later.
	 *
	 * <p>A second field rather than a retype: the family bases and every mod compiled against them reference
	 * {@code Registry}, and a field reference is matched by its descriptor, so retyping would trade this crash for
	 * the same one on the other side. The mirrored field is assigned right after the original store, from the same
	 * value.
	 *
	 * <p>Every widened slot gets one, not just the ones {@code registerDefaulted} filled: measured on this base,
	 * {@code LOOT_NUMBER_PROVIDER_TYPE} is stored from {@code registerSimple}, which returns plain {@code Registry} —
	 * so a rule keyed on the producer missed exactly the field fabric-api asked for first. The values themselves are
	 * adapted by {@code KernelRegistryViews.asDefaulted}, which hands back the original when it already answers as a
	 * defaulted registry and a delegating view when it does not (Forge's {@code NamespacedWrapper} lacks only
	 * {@code getDefaultKey()}).
	 */
	static boolean mirrorTheDefaultedRegistriesTheMergeWidened(ClassNode node) {
		if (!"net/minecraft/core/registries/BuiltInRegistries".equals(node.name)) return false;
		MethodNode clinit = findMethod(node, "<clinit>", "()V");
		if (clinit == null) return false;
		java.util.List<FieldInsnNode> stores = new java.util.ArrayList<>();
		for (AbstractInsnNode insn : clinit.instructions.toArray()) {
			if (insn instanceof FieldInsnNode store && store.getOpcode() == Opcodes.PUTSTATIC
					&& node.name.equals(store.owner) && "Lnet/minecraft/core/Registry;".equals(store.desc)) {
				stores.add(store);
			}
		}
		int mirrored = 0;
		for (FieldInsnNode store : stores) {
			boolean already = node.fields.stream().anyMatch(field -> field.name.equals(store.name)
					&& "Lnet/minecraft/core/DefaultedRegistry;".equals(field.desc));
			if (already) continue;
			node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, store.name,
					"Lnet/minecraft/core/DefaultedRegistry;", null, null));
			InsnList mirror = new InsnList();
			mirror.add(new FieldInsnNode(Opcodes.GETSTATIC, node.name, store.name, store.desc));
			// The stored value is a registry, but on this base it is Forge's plain NamespacedWrapper — it holds every
			// DefaultedRegistry method except getDefaultKey(). A bare CHECKCAST threw inside <clinit>; the view returns
			// the value itself when it already is one and a delegating DefaultedRegistry otherwise.
			mirror.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "net/forbric/kernel/runtime/KernelRegistryViews",
					"asDefaulted", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
			mirror.add(new TypeInsnNode(Opcodes.CHECKCAST, "net/minecraft/core/DefaultedRegistry"));
			mirror.add(new FieldInsnNode(Opcodes.PUTSTATIC, node.name, store.name,
					"Lnet/minecraft/core/DefaultedRegistry;"));
			clinit.instructions.insert(store, mirror);
			mirrored++;
		}
		if (mirrored == 0) return false;
		ForbricLog.info("[Forbric/MergedBaseCompat] " + mirrored + " registr(ies) now answer to DefaultedRegistry as"
				+ " well as Registry (BuiltInRegistries) — a mod compiled against the narrower type resolves them, and"
				+ " every reference that names Registry still finds the widened field");
		return true;
	}


	/**
	 * fabric-api-base calls {@code ResourceLocation.lambda$read$0(String, String)} — the lambda its own build named
	 * against a base whose {@code read} took two arguments. On 1.21.1 the only {@code lambda$read$0} takes
	 * {@code (String, ResourceLocationException)}, so the call dies with NoSuchMethodError in {@code Event.<clinit>}
	 * during Bootstrap, before any window exists. The two-String shape is exactly what {@code fromNamespaceAndPath}
	 * accepts, so the alias hands the call to it rather than guessing at the parser's internals.
	 */
	static boolean aliasTheVanillaLambdaTheGuestCallsByItsOfficialName(ClassNode node) {
		if (!"net/minecraft/resources/ResourceLocation".equals(node.name)) return false;
		final String desc = "(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;";
		for (MethodNode method : node.methods) {
			if (method.name.equals("lambda$read$0") && method.desc.equals(desc)) return false;
		}
		MethodNode builder = findMethod(node, "fromNamespaceAndPath", desc);
		if (builder == null || (builder.access & Opcodes.ACC_STATIC) == 0) return false;
		MethodNode alias = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
				"lambda$read$0", desc, null, null);
		alias.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		alias.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
		alias.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, "fromNamespaceAndPath", desc, false));
		alias.instructions.add(new InsnNode(Opcodes.ARETURN));
		alias.maxStack = 2;
		alias.maxLocals = 2;
		node.methods.add(alias);
		ForbricLog.info("[Forbric/MergedBaseCompat] net.minecraft.resources.ResourceLocation answers"
				+ " lambda$read$0(String, String) by handing it to fromNamespaceAndPath — a guest compiled against the"
				+ " older read() shape resolves the call instead of dying in Bootstrap");
		return true;
	}

	/**
	 * fabric-transfer-api-v1 builds its item packet codec as
	 * {@code StreamCodec.cast(first, getter, second, getter, constructor)} — the name that method carries on newer
	 * bases. On 1.21.1 the same five-argument shape is {@code composite}, so the guest's call found no method and
	 * Bootstrap died with NoSuchMethodError before any window existed. The alias answers the guest's spelling and
	 * hands it straight to the shape this line declares.
	 */
	static boolean answerTheStreamCodecCastTheGuestCalls(ClassNode node) {
		if (!"net/minecraft/network/codec/StreamCodec".equals(node.name)) return false;
		final String desc = "(Lnet/minecraft/network/codec/StreamCodec;Ljava/util/function/Function;"
				+ "Lnet/minecraft/network/codec/StreamCodec;Ljava/util/function/Function;"
				+ "Ljava/util/function/BiFunction;)Lnet/minecraft/network/codec/StreamCodec;";
		for (MethodNode method : node.methods) {
			if (method.name.equals("cast") && method.desc.equals(desc)) return false;
		}
		MethodNode composite = findMethod(node, "composite", desc);
		if (composite == null || (composite.access & Opcodes.ACC_STATIC) == 0) return false;
		MethodNode alias = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
				"cast", desc, null, null);
		for (int slot = 0; slot < 5; slot++) alias.instructions.add(new VarInsnNode(Opcodes.ALOAD, slot));
		alias.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, "composite", desc, true));
		alias.instructions.add(new InsnNode(Opcodes.ARETURN));
		alias.maxStack = 5;
		alias.maxLocals = 5;
		node.methods.add(alias);
		ForbricLog.info("[Forbric/MergedBaseCompat] net.minecraft.network.codec.StreamCodec answers"
				+ " cast(codec, getter, codec, getter, constructor) by handing it to composite — a guest built against"
				+ " the newer name resolves the call instead of dying in Bootstrap");
		return true;
	}

	/**
	 * Reads the stage id {@code fabric-rendering-v1} already rebuilt as a full id, instead of gluing the shader's
	 * namespace onto the front of it a second time.
	 *
	 * <p>Measured: {@code Exception caught during firing event: Invalid
	 * shaders/core/rendertype_entity_unlit_translucent.json: Non [a-z0-9/._-] character in path of location:
	 * neoforge:neoforge:shaders/core/rendertype_entity_unlit_translucent.vsh}, thrown from
	 * {@code ShaderInstance.getOrCreate} while NeoForge registered its shaders, and the client then never left the
	 * loading overlay — no crash report, render ticks still forwarding.
	 *
	 * <p>The mixin ({@code ShaderProgramMixin.modifyStageId}) is written against Yarn's shape, where the step after it
	 * is a ONE-argument {@code Identifier.of(String)}; the merged 1.21.1 base is Mojmap plus NeoForge's patches and
	 * reads {@code ResourceLocation.fromNamespaceAndPath(location.getNamespace(), stageId)} there. The mixin modifies
	 * the local, so it applies either way and hands a full id to a call expecting a path. Pointing that one call at
	 * {@code KernelShaders.stageId} keeps the namespace-less case on the base's own path and parses the case the
	 * mixin already resolved.
	 */
	static boolean readTheStageIdTheGuestRebuiltAsTheIdItAlreadyIs(ClassNode node) {
		if (!"net/minecraft/client/renderer/ShaderInstance".equals(node.name)) return false;
		final String desc = "(Lnet/minecraft/server/packs/resources/ResourceProvider;"
				+ "Lcom/mojang/blaze3d/shaders/Program$Type;Ljava/lang/String;)Lcom/mojang/blaze3d/shaders/Program;";
		MethodNode getOrCreate = findMethod(node, "getOrCreate", desc);
		if (getOrCreate == null) return false;
		boolean changed = false;
		for (AbstractInsnNode insn : getOrCreate.instructions) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			// 1.21.x calls the type ResourceLocation, 26.x calls it Identifier. Both spell this factory the same
			// way and both take (namespace, path), so the rewrite keeps whatever descriptor it found.
			if (!ID_TYPES.contains(call.owner)) continue;
			if (!"fromNamespaceAndPath".equals(call.name)) continue;
			if (!call.desc.startsWith("(Ljava/lang/String;Ljava/lang/String;)L")) continue;
			if (!call.desc.endsWith("L" + call.owner + ";")) continue;
			// Same descriptor, same two operands on the stack: only the owner and name change.
			call.owner = "net/forbric/kernel/runtime/KernelShaders";
			call.name = "stageId";
			call.itf = false;
			changed = true;
		}
		if (changed) {
			ForbricLog.info("[Forbric/MergedBaseCompat] ShaderInstance.getOrCreate builds its stage id through"
					+ " KernelShaders.stageId - fabric-rendering-v1 hands that step a full id (it is written against"
					+ " the one-argument Identifier.of of Yarn), and prefixing the namespace again made every"
					+ " neoforge and forge shader an invalid id inside RegisterShadersEvent");
		}
		return changed;
	}

	static boolean makeTheGeneratedDispatcherTargetsPublic(ClassNode node) {
		if (!node.name.startsWith("net/minecraftforge/")) return false;
		if (!node.name.endsWith("$EventDispatcher")) return false;
		if ((node.access & Opcodes.ACC_PUBLIC) != 0) return false;
		node.access = (node.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
		ForbricLog.info("[Forbric/MergedBaseCompat] " + node.name.replace('/', '.')
				+ " is public — the event bus delivers to it from a generated class in a loader of its own, so a "
				+ "package-private dispatch target could not be reached at all");
		return true;
	}
	static boolean giveForgeServerEventsTheNoArgConstructorTheyAreProbedWith(ClassNode node) {
		// ANY MinecraftForge event in ANY package, not a list of two packages. Measured on 1.21.1: fixing
		// net/minecraftforge/data/event/ only moved the same NoSuchMethodException one class along --
		// "net.minecraftforge.registries.RegisterEvent.<init>()" -- because ForgeMod's constructor subscribes
		// several event types and each one is probed the same way. Enumerating the packages ForgeMod happens to
		// touch today would leave the next subscription, in the next class, failing the same way: the predicate is
		// "a MinecraftForge class that extends the bus's Event", which is exactly what EventListenerHelper probes.
		if (!node.name.startsWith("net/minecraftforge/")) return false;
		// Nested events are the ones the bus probes most: ForgeMod subscribes TickEvent$ServerTickEvent$Pre and
		// TickEvent$ServerTickEvent$Post, whose names end in "$Pre"/"$Post", not "Event". A class named for an event
		// anywhere in its qualified name is the same probe target.
		if (!node.name.endsWith("Event") && !node.name.contains("Event$")) return false;
		// NO CLASS-NAME LITERALS: the superclass to chain to is node.superName itself. The first version wrote
		// "net/minecraftforge/eventbus/api/Event" inline and ForeignTypeTest named it -- that concept is spelled out
		// under both Forge families, and ForeignType.EVENT is the 26.2 spelling (eventbus.internal.Event), so a
		// literal here is exactly the "one half updated, the other missed" the test exists to catch.
		//
		// The two cases reduce to one:
		//   super is a net/minecraftforge/eventbus/ base   -> chain to it directly (Event)
		//   super is ServerLifecycleEvent                 -> chain to it, whose own synthetic ctor chains to Event
		String superName = node.superName;
		if (superName == null) return false;
		boolean chainToBusBase = superName.startsWith("net/minecraftforge/eventbus/");
		boolean chainToLifecycle = superName.endsWith("/ServerLifecycleEvent");
		// A nested event chains to its own parent event (TickEvent$ServerTickEvent$Pre -> TickEvent$ServerTickEvent),
		// which is itself an event this repair gives a no-arg constructor to, so the chain terminates at Event.
		// The parent lives wherever its package is: net/minecraftforge/event/, net/minecraftforge/client/event/,
		// net/minecraftforge/common/event/ and the like -- ModelEvent$RegisterGeometryLoaders is the measured case
		// (its super is net/minecraftforge/client/event/ModelEvent, which carries the protected no-arg constructor).
		boolean chainToParentEvent = superName.startsWith("net/minecraftforge/") && superName.contains("/event/");
		if (!chainToBusBase && !chainToLifecycle && !chainToParentEvent) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if ("<init>".equals(method.name) && "()V".equals(method.desc)) return false; // already there
		}
		org.objectweb.asm.tree.MethodNode ctor = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_PUBLIC,
				"<init>", "()V", null, null);
		ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		ctor.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
				superName, "<init>", "()V", false));
		ctor.instructions.add(new InsnNode(Opcodes.RETURN));
		ctor.maxStack = 1;
		ctor.maxLocals = 1;
		node.methods.add(ctor);
		ForbricLog.info("[Forbric/MergedBaseCompat] " + node.name.replace('/', '.')
				+ " gets the no-arg constructor Forge's EventListenerHelper probes it with -- a concrete event class "
				+ "is instantiated through one to obtain its ListenerList, and none existed");
		return true;
	}

	/**
	 * Gives an FML lifecycle event a no-arg constructor that DELEGATES to its own shortest existing constructor.
	 *
	 * <p>Why a second strategy rather than widening the first: the first decides from the immediate superclass, and
	 * this family is one indirection deeper -- Event &lt;- ModLifecycleEvent &lt;- FMLCommonSetupEvent. Widening it would
	 * mean either chaining to a super() that may not exist, or reading other classes to find out, and either way the
	 * answer depends on visit order.
	 *
	 * <p>Delegating to the class's OWN constructor needs nothing outside this ClassNode: pick the &lt;init&gt; with the
	 * fewest parameters, push null for every reference and zero for every primitive, and INVOKESPECIAL it. The probe
	 * discards the instance after reading its ListenerList, so the arguments are never observed.
	 *
	 * <p>WHAT THIS DOES NOT DO: it does not give the event meaningful state. A caller that inspects the instance would
	 * find nulls. That is acceptable only because the one consumer in EventListenerHelper.computeListenerList calls
	 * getListenerList() and nothing else.
	 */
	static boolean delegateAProbedEventsNoArgConstructorToItsOwnShortestOne(ClassNode node) {
		if (!node.name.startsWith("net/minecraftforge/fml/event/")) return false;
		org.objectweb.asm.tree.MethodNode shortest = null;
		int shortestArity = Integer.MAX_VALUE;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"<init>".equals(method.name)) continue;
			if ("()V".equals(method.desc)) return false; // already has one
			int arity = org.objectweb.asm.Type.getArgumentTypes(method.desc).length;
			if (arity < shortestArity) {
				shortestArity = arity;
				shortest = method;
			}
		}
		if (shortest == null) return false; // only a no-arg exists, handled above
		org.objectweb.asm.tree.MethodNode ctor = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_PUBLIC,
				"<init>", "()V", null, null);
		ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		for (org.objectweb.asm.Type arg : org.objectweb.asm.Type.getArgumentTypes(shortest.desc)) {
			switch (arg.getSort()) {
				case org.objectweb.asm.Type.BOOLEAN, org.objectweb.asm.Type.BYTE, org.objectweb.asm.Type.CHAR,
						org.objectweb.asm.Type.SHORT, org.objectweb.asm.Type.INT ->
						ctor.instructions.add(new InsnNode(Opcodes.ICONST_0));
				case org.objectweb.asm.Type.LONG -> ctor.instructions.add(new InsnNode(Opcodes.LCONST_0));
				case org.objectweb.asm.Type.FLOAT -> ctor.instructions.add(new InsnNode(Opcodes.FCONST_0));
				case org.objectweb.asm.Type.DOUBLE -> ctor.instructions.add(new InsnNode(Opcodes.DCONST_0));
				default -> ctor.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			}
		}
		ctor.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
				node.name, "<init>", shortest.desc, false));
		ctor.instructions.add(new InsnNode(Opcodes.RETURN));
		ctor.maxStack = Math.max(1, shortestArity * 2 + 1);
		ctor.maxLocals = 1;
		node.methods.add(ctor);
		ForbricLog.info("[Forbric/MergedBaseCompat] " + node.name.replace('/', '.')
				+ " gets a no-arg constructor that delegates to its own " + shortest.desc
				+ " -- FML's lifecycle events are probed for a no-arg ctor to read a ListenerList, and their chain "
				+ "(Event <- ModLifecycleEvent <- event) is one level deeper than the superclass-based strategy reaches");
		return true;
	}

	/**
	 * Makes NeoForge's bootstrap loop tolerate a null tick instead of calling it.
	 *
	 * <p>One opcode swap, at the only {@code Runnable.run()} in the loop: INVOKEINTERFACE becomes an INVOKESTATIC into
	 * the runtime set. The receiver is popped either way, the instruction count is unchanged, and no StackMapTable is
	 * needed -- which matters because this kernel can only use COMPUTE_MAXS.
	 *
	 * <p>NOT done by emptying the method: offset 9 submits the bootstrap TASK to the executor, so a neuter here would
	 * stop the boot from running at all rather than from crashing.
	 */
	static boolean runTheSplashTickOnlyWhenItExists(ClassNode node) {
		if (!"net/neoforged/fml/loading/BackgroundWaiter".equals(node.name)) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"runAndTick".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)) continue;
				if (call.getOpcode() != Opcodes.INVOKEINTERFACE) continue;
				if (!"java/lang/Runnable".equals(call.owner)) continue;
				if (!"run".equals(call.name) || !"()V".equals(call.desc)) continue;
				call.setOpcode(Opcodes.INVOKESTATIC);
				call.owner = "net/forbric/kernel/runtime/ForbricNullSafe";
				call.name = "runOrSkip";
				call.desc = "(Ljava/lang/Runnable;)V";
				call.itf = false;
				ForbricLog.info("[Forbric/MergedBaseCompat] BackgroundWaiter.runAndTick calls its splash tick through "
						+ "the null-safe wrapper -- NeoForge passes null when no early window is running, which is every "
						+ "kernel launch, and the loop called it anyway from Main.main:114");
				return true;
			}
		}
		return false;
	}

	/**
	 * Answers the loading-overlay handoff without asking a provider that refuses it.
	 *
	 * <p>ImmediateWindowHandler.loadingOverlay is completeProgress then provider.loadingOverlay(...) then areturn. The
	 * provider call is offset 13; DisplayWindow answers it with IllegalStateException("How did you get here?"). One
	 * opcode swap to a static that returns the caller's first Supplier keeps the stack shape and the instruction count,
	 * so no frames are needed.
	 */
	static boolean answerTheLoadingOverlayWhenNoEarlyWindowExists(ClassNode node) {
		if (!"net/neoforged/fml/loading/ImmediateWindowHandler".equals(node.name)) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"loadingOverlay".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)) continue;
				if (call.getOpcode() != Opcodes.INVOKEINTERFACE) continue;
				if (!"net/neoforged/neoforgespi/earlywindow/ImmediateWindowProvider".equals(call.owner)) continue;
				if (!"loadingOverlay".equals(call.name)) continue;
				call.setOpcode(Opcodes.INVOKESTATIC);
				call.owner = "net/forbric/kernel/runtime/ForbricLoadingOverlay";
				call.name = "buildOverlay";
				call.desc = "(Lnet/neoforged/neoforgespi/earlywindow/ImmediateWindowProvider;Ljava/util/function/Supplier;"
						+ "Ljava/util/function/Supplier;Ljava/util/function/Consumer;Z)Ljava/util/function/Supplier;";
				call.itf = false;
				ForbricLog.info("[Forbric/MergedBaseCompat] the loading overlay comes from the caller instead of the "
						+ "early-window provider -- DisplayWindow answers that handoff with a sentinel");
				return true;
			}
		}
		return false;
	}

	/**
	 * Makes the client's own pack serve every namespace the merged base carries.
	 *
	 * <p>VanillaPackResources.getNamespaces is two instructions and a return; the load and the field read are replaced
	 * by one static call and one NOP. Instruction count unchanged, no branch added, so no frames are needed.
	 */
	static boolean serveEveryNamespaceTheMergedBaseCarries(ClassNode node) {
		if (!"net/minecraft/server/packs/VanillaPackResources".equals(node.name)) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"getNamespaces".equals(method.name)) continue;
			AbstractInsnNode first = method.instructions.getFirst();
			String expected = "(Lnet/minecraft/server/packs/PackType;)Ljava/util/Set;";
			if (!expected.equals(method.desc)) continue;
			if (!(first instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD) continue;
			AbstractInsnNode second = first.getNext();
			if (!(second instanceof FieldInsnNode read) || read.getOpcode() != Opcodes.GETFIELD) continue;
			org.objectweb.asm.tree.MethodInsnNode call = new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
					"net/forbric/kernel/runtime/ForbricVanillaNamespaces", "all", "()Ljava/util/Set;", false);
			method.instructions.set(first, call);
			method.instructions.set(second, new InsnNode(Opcodes.NOP));
			ForbricLog.info("[Forbric/MergedBaseCompat] the client pack serves every namespace the merged base carries "
					+ "-- its own set named only vanilla, so assets/neoforge could not be resolved and NeoForge's "
					+ "shader registration died on a file that is present");
			return true;
		}
		return false;
	}

	/**
	 * Points NeoForge's DeferredHolder at the plain root registry the registration window actually wrote to.
	 *
	 * <p>DeferredHolder.getRegistry() is {@code BuiltInRegistries.REGISTRY.get(key.registry())} and bind() then asks
	 * that registry {@code getHolder(key)}. On this base REGISTRY is the Forge-wrapped view (KernelLifecycle's own
	 * comment says so) while everything registered lands in WRITABLE_REGISTRY, so a registered entry is present in
	 * {@code BuiltInRegistries.ATTRIBUTE.keySet()} and simultaneously missing from the lookup.
	 *
	 * <p>One GETSTATIC replaced by one INVOKESTATIC: both push a single reference, the instruction count is unchanged,
	 * and the helper decides at runtime whether WRITABLE_REGISTRY exists on this line.
	 */
	static boolean resolveDeferredHoldersThroughTheWritableRoot(ClassNode node) {
		if (!"net/neoforged/neoforge/registries/DeferredHolder".equals(node.name)) return false;
		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"getRegistry".equals(method.name)) continue;
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (!(insn instanceof FieldInsnNode read)) continue;
				if (read.getOpcode() != Opcodes.GETSTATIC) continue;
				if (!"net/minecraft/core/registries/BuiltInRegistries".equals(read.owner)) continue;
				if (!"REGISTRY".equals(read.name)) continue;
				org.objectweb.asm.tree.MethodInsnNode call = new org.objectweb.asm.tree.MethodInsnNode(
						Opcodes.INVOKESTATIC, "net/forbric/kernel/runtime/ForbricRegistryRoot", "forLookup",
						"()Lnet/minecraft/core/Registry;", false);
				method.instructions.set(insn, call);
				ForbricLog.info("[Forbric/MergedBaseCompat] DeferredHolder resolves through the writable root -- "
						+ "REGISTRY is Forge-wrapped here and NeoForge's own attributes were registered behind it");
				return true;
			}
		}
		return false;
	}

	/**
	 * Lets Item.initClient's client-extension consumer accept either ecosystem's IClientItemExtensions.
	 *
	 * <p>The merge kept MinecraftForge's constructor hook on {@code Item.<init>}: {@code initClient()} builds a
	 * {@code Consumer<net.minecraftforge.client.extensions.common.IClientItemExtensions>} through
	 * {@code lambda$initClient$0} and calls {@code initializeClient(Consumer)}. That method's parameter erases to
	 * {@code Consumer}, so on the merged class it is the same method NeoForge mods override with
	 * {@code Consumer<net.neoforged.neoforge.client.extensions.common.IClientItemExtensions>} — and when a
	 * NeoForge mod's override hands the consumer an object implementing NEOFORGE's interface (Create's
	 * {@code SimpleCustomRenderer}), the generated LambdaMetafactory wrapper casts it to MinecraftForge's
	 * interface and throws ClassCastException inside {@code Item.<init>}. That aborts the mod's registry event
	 * mid-way (Create's registrate listener died on create:cardboard_sword, leaving create:andesite_alloy and
	 * friends unbound for RegisterColorHandlersEvent).
	 *
	 * <p>The repair widens the bootstrap's instantiated method type and the lambda's parameter from
	 * MinecraftForge's interface to {@code Object}. Both Forge mods (passing a MinecraftForge
	 * IClientItemExtensions) and NeoForge mods (passing a NeoForge IClientItemExtensions) then populate
	 * {@code renderProperties} without a cast, which is all {@code lambda$initClient$0} does besides the
	 * {@code properties == this} guard. The invokedynamic instruction itself keeps its shape and name; only the
	 * lambda method descriptor, the bootstrap method handle and the instantiated type change. The lambda's only
	 * StackMapTable entry is a {@code same} frame, which is relative to the method descriptor's initial frame, so
	 * no frame data needs rewriting. Guarded on the exact Forge shape: exactly one {@code initClient()}
	 * invokedynamic {@code accept(Item)Consumer}, its implMethod takes MinecraftForge's IClientItemExtensions,
	 * the lambda has no casts, compares its parameter to {@code this} and assigns {@code renderProperties}.
	 */
	static boolean acceptBothClientExtensionsInItemInitClient(ClassNode node) {
		String item = "net/minecraft/world/item/Item";
		String forgeExtensions = "Lnet/minecraftforge/client/extensions/common/IClientItemExtensions;";
		String objectConsumer = "(Ljava/lang/Object;)V";
		if (!item.equals(node.name) || node.methods == null || node.fields == null) return false;
		boolean hasRenderProperties = false;
		for (FieldNode field : node.fields) {
			if ("renderProperties".equals(field.name) && "Ljava/lang/Object;".equals(field.desc)) hasRenderProperties = true;
		}
		if (!hasRenderProperties) return false;

		MethodNode lambda = null, initClient = null, initializeClient = null;
		for (MethodNode method : node.methods) {
			if ("lambda$initClient$0".equals(method.name) && ("(" + forgeExtensions + ")V").equals(method.desc)) {
				if (lambda != null) return false;
				lambda = method;
			}
			if ("initClient".equals(method.name) && "()V".equals(method.desc)) {
				if (initClient != null) return false;
				initClient = method;
			}
			if ("initializeClient".equals(method.name) && "(Ljava/util/function/Consumer;)V".equals(method.desc)) {
				if (initializeClient != null) return false;
				initializeClient = method;
			}
		}
		if (lambda == null || initClient == null || initializeClient == null) return false;

		InvokeDynamicInsnNode consumer = null;
		int consumerCount = 0;
		for (AbstractInsnNode insn = initClient.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof InvokeDynamicInsnNode indy)) continue;
			if (!"accept".equals(indy.name) || !"(Lnet/minecraft/world/item/Item;)Ljava/util/function/Consumer;".equals(indy.desc)) continue;
			consumerCount++;
			consumer = indy;
		}
		if (consumerCount != 1 || consumer == null) return false;
		if (!"java/lang/invoke/LambdaMetafactory".equals(consumer.bsm.getOwner())
				|| !"metafactory".equals(consumer.bsm.getName())
				|| consumer.bsmArgs == null || consumer.bsmArgs.length != 3) return false;
		if (!(consumer.bsmArgs[0] instanceof Type sam) || !objectConsumer.equals(sam.getDescriptor())) return false;
		if (!(consumer.bsmArgs[1] instanceof Handle impl)) return false;
		if (!item.equals(impl.getOwner()) || !"lambda$initClient$0".equals(impl.getName())
				|| impl.getTag() != Opcodes.H_INVOKEVIRTUAL || !("(" + forgeExtensions + ")V").equals(impl.getDesc())) return false;
		if (!(consumer.bsmArgs[2] instanceof Type instantiated)
				|| !("(" + forgeExtensions + ")V").equals(instantiated.getDescriptor())) return false;

		boolean assignsRenderProperties = false, comparesThis = false;
		for (AbstractInsnNode insn = lambda.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof TypeInsnNode cast && forgeExtensions.equals("L" + cast.desc + ";")) return false;
			if (insn instanceof FieldInsnNode field) {
				if (field.desc.contains(forgeExtensions)) return false;
				if (field.getOpcode() == Opcodes.PUTFIELD && item.equals(field.owner)
						&& "renderProperties".equals(field.name) && "Ljava/lang/Object;".equals(field.desc)) {
					assignsRenderProperties = true;
				}
			}
			if (insn instanceof MethodInsnNode call && call.desc.contains(forgeExtensions)) return false;
			int op = insn.getOpcode();
			if (op == Opcodes.IF_ACMPNE || op == Opcodes.IF_ACMPEQ) comparesThis = true;
		}
		// The lambda must be exactly the two-instruction guard/assign shape: compare with this, store renderProperties.
		if (!assignsRenderProperties || !comparesThis) return false;

		lambda.desc = objectConsumer;
		consumer.bsmArgs[1] = new Handle(Opcodes.H_INVOKEVIRTUAL, item, "lambda$initClient$0", objectConsumer, false);
		consumer.bsmArgs[2] = Type.getMethodType(objectConsumer);
		if (lambda.localVariables != null) {
			for (LocalVariableNode local : lambda.localVariables) {
				if (local.index == 1 && forgeExtensions.equals(local.desc)) local.desc = "Ljava/lang/Object;";
			}
		}
		ForbricLog.info("[Forbric/MergedBaseCompat] Item.initClient's client-extension consumer now takes Object -- "
				+ "its constructor hook is MinecraftForge's but initializeClient(Consumer) is what NeoForge mods "
				+ "override, so the cast to MinecraftForge's IClientItemExtensions rejected NeoForge extensions");
		return true;
	}
}

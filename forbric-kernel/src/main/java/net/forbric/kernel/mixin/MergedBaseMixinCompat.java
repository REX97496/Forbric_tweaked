/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Function;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.json.JsonFormat;
import org.objectweb.asm.tree.*;

/** Source-discovered SDK protocol conflicts. A configuration, package or handler name never decides policy. */
public final class MergedBaseMixinCompat {
    private MergedBaseMixinCompat() { }
    public static boolean enabled(){return !"off".equalsIgnoreCase(System.getProperty("forbric.mergedBaseCompat","on"));}
    /** Discovered entries are identities used for attribution after their contents have been judged. */
    public static final List<String> SUPPRESSED_MIXINS=new CopyOnWriteArrayList<>();
    public static final List<String> SUPPRESSED_UNLESS_PRUNED=List.of();
    public static final List<String> KEPT_MIXINS=List.of();
    public static final Set<String> DISABLED_CONFIGS=Set.of();
    public record PinnedContract(String pin,String target,String contract) { }
    public static final List<PinnedContract> PINNED_CONTRACTS=new CopyOnWriteArrayList<>();
    private static final Map<String,String> SOURCES=new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String,String> REASONS=new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean indexed;
    static synchronized void discoverAll(Function<String,byte[]> resources) {
        if(indexed)return;indexed=true;
        for(String config:ForbricMixinService.registeredConfigNames())discover(config,resources.apply(config),resources);
    }
    static synchronized void discover(String configName,byte[] configBytes,Function<String,byte[]> resources) {
        if(configName==null||configBytes==null||resources==null)return;
        SUPPRESSED_MIXINS.removeIf(entry->entry.startsWith(configName+":"));
        PINNED_CONTRACTS.removeIf(row->row.pin().startsWith(configName+":"));
        REASONS.keySet().removeIf(entry->entry.startsWith(configName+":"));
        SOURCES.keySet().removeIf(entry->entry.startsWith(configName+":"));
        try(var reader=new InputStreamReader(new ByteArrayInputStream(configBytes),StandardCharsets.UTF_8)) {
            UnmodifiableConfig config=JsonFormat.fancyInstance().createParser().parse(reader);
            Object packageValue=config.get(List.of("package"));if(!(packageValue instanceof String pkg))return;
            // The class each mixin was compiled against, where the adapters read a point written without its owner or
            // descriptor: the declaring mod's family, published before any config is read, since a mixin's own family is
            // noted only after this runs.
            net.forbric.api.Ecosystem family=MixinConfigOwners.ecosystemOf(configName);
            BiFunction<net.forbric.api.Ecosystem,String,ClassNode> natives=(asked,owner)->NativeGameReferences.reference(asked!=null?asked:family,owner);
            for(String section:List.of("mixins","client","server")) {
                Object entries=config.get(List.of(section));if(!(entries instanceof List<?> list))continue;
                for(Object value:list)if(value instanceof String entry) {
                    byte[] bytes=resources.apply(pkg.replace('.','/')+"/"+entry.replace('.','/')+".class");if(bytes==null)continue;
                    ClassNode node=new ClassNode();new org.objectweb.asm.ClassReader(bytes).accept(node,org.objectweb.asm.ClassReader.EXPAND_FRAMES);
                    String identity=configName+":"+entry;SOURCES.put(identity,node.name.replace('/','.'));
                    if(!enabled()||explicitlyKept(identity))continue;
                    String reason=refusal(node,resources,natives);
                    if(reason==null)continue;
                    SUPPRESSED_MIXINS.add(identity);REASONS.put(identity,reason);
                    for(String target:MixinFit.mixinTargets(node))for(String contract:MixinFit.contributedInterfaces(node)) {
                        PinnedContract row=new PinnedContract(identity,target,contract);if(!PINNED_CONTRACTS.contains(row))PINNED_CONTRACTS.add(row);
                    }
                }
            }
        }catch(Exception unreadable){net.forbric.kernel.util.ForbricLog.debug("[Forbric/Mixin] cannot inspect source protocols in %s: %s",configName,unreadable.toString());}
    }
    /**
     * Why the source mixin cannot apply to this base at all, or null: it declares a {@code @Shadow} field that none of
     * its targets, nor any of their superclasses, declare under that name.
     *
     * <p>Mixin locates a shadow by name in the target's hierarchy and refuses the <em>whole</em> mixin when it finds
     * nothing, so this is the decision Mixin is about to take, taken here first — with the field and the target named.
     * Measured cause on the 1.21.1 merged base: fabric-registry-sync-v0's {@code BlockColorsMixin} and
     * {@code ItemColorsMixin} and fabric-rendering-v1's same-named pair shadow an {@code IdMapper} field
     * ({@code field_1995}, {@code field_1996}) that this base does not have — {@code BlockColors} keeps
     * {@code private final Map<Block, BlockColor> blockColors} and {@code ItemColors} keeps
     * {@code private final Map<Item, ItemColor> itemColors}. Their whole feature (handing the {@code IdMapper} to
     * {@code IdListTracker}) has nothing to wire here, and the kernel's own colour repair already made lookup use the
     * key the registration wrote.
     */
    static String unresolvedShadow(ClassNode node,Function<String,ClassNode> classes) {
        List<String> targets=MixinFit.mixinTargets(node);
        if(targets.isEmpty()||classes==null)return null;
        List<String> missing=new ArrayList<>();
        for(FieldNode field:node.fields) {
            if(!shadowsField(field))continue;
            int verdict=ABSENT;
            for(String target:targets) verdict=Math.max(verdict,declaresField(classes,target,field.name));
            // UNREADABLE is not evidence: a class this pass cannot open (an inner class the loader will not hand out,
            // measured for GameRuleCommand$1) leaves the field unjudged rather than refused. The three verdicts are
            // kept apart so "absent" and "cannot see" stop being the same answer.
            if(verdict==ABSENT)missing.add(field.name);
        }
        if(missing.isEmpty())return null;
        return "source @Shadow field(s) "+String.join(", ",missing)+" are not declared by "+String.join(", ",targets)
                +" nor by their superclasses on this base, so Mixin refuses the whole mixin; what it wires is not here to wire";
    }

    private static final int ABSENT=0, UNREADABLE=1, FOUND=2;
    private static boolean shadowsField(FieldNode field) {
        if(field.visibleAnnotations==null)return false;
        for(AnnotationNode annotation:field.visibleAnnotations)
            if("Lorg/spongepowered/asm/mixin/Shadow;".equals(annotation.desc))return true;
        return false;
    }
    private static int declaresField(Function<String,ClassNode> classes,String internal,String name) {
        Set<String> seen=new HashSet<>();
        String current=internal;
        for(int depth=0;current!=null&&depth<16&&seen.add(current);depth++) {
            ClassNode owner=classes.apply(current);
            if(owner==null)return UNREADABLE; // never refuse on evidence this file cannot see
            for(FieldNode field:owner.fields)if(field.name.equals(name))return FOUND;
            current=owner.superName;
        }
        return ABSENT;
    }
    /**
     * Why the source mixin is refused, or null. {@code natives} gives the class the mod was compiled against: each gate
     * recognises a protocol with the same reading of its points as the adapter it guards, so a point written without its
     * owner or descriptor is recognised — and refused when it cannot be adapted — exactly where the adapter would serve it.
     */
    static String refusal(ClassNode node,Function<String,byte[]> resources,BiFunction<net.forbric.api.Ecosystem,String,ClassNode> natives) {
        Function<String,ClassNode> classes=name->parse(resources.apply(name+".class"));
        // The registry-sync client mixins shadow numeric-ID maps the merged base replaced with object-keyed maps;
        // dropping their dead tracking hook leaves a harmless empty mixin, so they must not be refused as unshadable.
        if(FabricRegistrySyncMixinAdapter.adapt(copy(node),classes,false)>0)return null;
        // Fabric networking's packet-codec wrappers target the two-argument CustomPacketPayload.codec the merged
        // base replaced; dropping those dead handlers leaves nothing for the gates below to reject.
        if(FabricNetworkingMixinAdapter.adapt(copy(node),classes,false)>0)return null;
        // Before any gate reads a @Shadow: a field whose type this base re-typed (Forge and NeoForge both replace
        // BlockColors' IdMapper with a Map) is pointed at the field the base really declares, so the gates below judge
        // the mixin as it will be handed to Mixin rather than as the other lines compiled it. Round 206: without this
        // the source-protocol gate answered "source @Shadow field(s) field_1995 are not declared by
        // net/minecraft/client/color/block/BlockColors" and suppressed the whole mixin before any repair could run.
        MixinRetypedShadowBind.apply(node,classes);
        String shadow=unresolvedShadow(node,classes);
        if(shadow!=null)return shadow;
        // The pair is proved through the host's local variable table (the callback's @Local names the Reader), which
        // MixinFit.parse drops; read the host whole, as the pruner's own lookup does, or the check never fires.
        if(!net.forbric.kernel.transform.GuestInjectorPruner.enabled()&&net.forbric.kernel.transform.GuestInjectorPruner.unsafeWithoutPruning(node,name->whole(resources.apply(name+".class"))))
            return "source has a closed consuming-Reader callback pair which cannot remain half-applied while pruning is disabled";
        if(FabricRegistryInitializationMixinAdapter.conflicts(node,natives)&&FabricRegistryInitializationMixinAdapter.adapt(copy(node),classes,natives)==0)
            return "source callback repeats or defers the kernel-owned registry freeze; its tracker protocol could not be adapted";
        if(FabricRegistryLoaderMixinAdapter.matches(node,natives)&&FabricRegistryLoaderMixinAdapter.adapt(copy(node),classes,natives)==0)
            return "registry-loader: source ScopedValue callback propagation does not fit the current registry-loader overloads";
        if(FabricCreativePagerMixinAdapter.matches(node)&&FabricCreativePagerMixinAdapter.adapt(copy(node),name->parse(resources.apply(name+".class")))==0)
            return "source implements a second creative pager, and its keyboard callback could not share the carrier pager";
        if(ForbricMixinService.registerSourceCallbacks(node))
            return "the complete original callback group is registered on its proved current caller/bridge contract; final definitions witness its retained bodies";
        String loot=bridgedLootDispatch(node,resources);
        if(loot!=null)return loot;
        return null;
    }
    /**
     * A source that fires the loot reload's public events itself, from the class whose reload the kernel's loot bridge
     * fires them for, and whose callback group was not proved for the generated helper (another build, a fork, a
     * recompile). The bridge then asks fabric-loot-api's public events itself, so they still fire once: a source left in
     * would fire them a second time, or half-apply on the reordered merged lambdas. Decided by what the source dispatches,
     * never by which build of which module it is; the injectors that neither dispatch nor share the dispatchers' state
     * are named in the reason, since they go with it.
     */
    private static String bridgedLootDispatch(ClassNode node,Function<String,byte[]> resources) {
        String seam=net.forbric.kernel.transform.LootTableEventBridgeInjector.TARGET_INTERNAL;
        if(!net.forbric.kernel.transform.LootTableEventBridgeInjector.enabled()||!MixinFit.mixinTargets(node).contains(seam))return null;
        Map<MethodNode,Set<String>> dispatchers=net.forbric.kernel.transform.LootTableEventBridgeInjector.dispatchers(node);
        if(dispatchers.isEmpty())return null;
        if(!net.forbric.kernel.transform.LootTableEventBridgeInjector.routable(parse(resources.apply(seam+".class"))))return null;
        Set<String> events=new TreeSet<>();for(Set<String> fired:dispatchers.values())events.addAll(fired);
        List<String> outside=net.forbric.kernel.transform.LootTableEventBridgeInjector.outsideDispatchGroup(node,dispatchers.keySet(),m->MixinFit.injectorOf(m)!=null)
                .stream().map(m->m.name).toList();
        return "source dispatches LootTableEvents "+events+" on the loot reload the kernel's loot bridge dispatches them from; its "
                +"callback group is not proved equivalent, so the bridge asks fabric-loot-api's public events once instead"
                +(outside.isEmpty()?"":"; left out with it, outside that group: "+outside);
    }
    private static ClassNode copy(ClassNode node){org.objectweb.asm.ClassWriter writer=new org.objectweb.asm.ClassWriter(0);node.accept(writer);return MixinFit.parse(writer.toByteArray());}
    private static ClassNode parse(byte[] bytes){return bytes==null?null:MixinFit.parse(bytes);}
    private static ClassNode whole(byte[] bytes){if(bytes==null)return null;ClassNode node=new ClassNode();new org.objectweb.asm.ClassReader(bytes).accept(node,0);return node;}
    private static boolean explicitlyKept(String identity){for(String value:System.getProperty("forbric.keepMixins","").split(","))if(value.trim().equals(identity))return true;return false;}
    public static boolean sourceMayBeClaimed(String name){return enabled()&&SOURCES.entrySet().stream().anyMatch(entry->entry.getValue().equals(name.replace('/','.'))&&!explicitlyKept(entry.getKey()));}
    static String reason(String config,String entry){return REASONS.get(config+":"+entry);}
    public static boolean pinInForce(String pin){int colon=pin==null?-1:pin.indexOf(':');return colon>0&&ForbricMixinService.suppressedMixinsFor(pin.substring(0,colon)).contains(pin.substring(colon+1));}
    public static boolean contractSuppressed(String target,String contract){return PINNED_CONTRACTS.stream().anyMatch(row->row.target().equals(target)&&row.contract().equals(contract)&&pinInForce(row.pin()));}
    public static boolean targetSuppressed(String target){return SUPPRESSED_MIXINS.stream().anyMatch(pin->PINNED_CONTRACTS.stream().anyMatch(row->row.pin().equals(pin)&&row.target().equals(target))&&pinInForce(pin));}
    public static boolean protocolSuppressed(String protocol){return REASONS.entrySet().stream().anyMatch(entry->entry.getValue().startsWith(protocol+":")&&pinInForce(entry.getKey()));}
    static void reset(){indexed=false;SUPPRESSED_MIXINS.clear();PINNED_CONTRACTS.clear();REASONS.clear();SOURCES.clear();}
}

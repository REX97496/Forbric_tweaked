/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Moves fabric-resource-loader-v0's {@code filterKnownPacks} {@code @ModifyArg} onto the method that now builds the
 * registries-sync task.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) and against the remapped guest jar:
 * <ul>
 * <li>{@code ServerConfigurationNetworkHandlerMixin.filterKnownPacks(List)List} is
 * {@code @ModifyArg(method = "startConfiguration()V", at = @At(value = "INVOKE", target =
 * "Lnet/minecraft/server/network/SynchronizeRegistriesTask;{@code <init>}(Ljava/util/List;
 * Lnet/minecraft/registry/CombinedDynamicRegistries;)V", ordinal = 0))}.</li>
 * <li>The yarn refmap already translates the call target to
 * {@code Lnet/minecraft/server/network/config/SynchronizeRegistriesTask;{@code <init>}(Ljava/util/List;
 * Lnet/minecraft/core/LayeredRegistryAccess;)V} — the merged task lives in the {@code config} subpackage and takes a
 * {@code LayeredRegistryAccess} — but the constructor call is no longer in {@code startConfiguration()V}: NeoForge
 * split that method so it only sends the unregister/register/query payloads and a ping, and moved the rest (server
 * links, enabled features, {@code ConfigurationInitialization.configureEarlyTasks}, the {@code new
 * SynchronizeRegistriesTask(list, layeredRegistryAccess)} at offsets 139-148 and the join-world task) into
 * {@code runConfiguration()V}, which {@code handlePong(ServerboundPongPacket)} calls when ping id 0 comes back.</li>
 * </ul>
 *
 * <p>The move is only made when the host proves it: {@code startConfiguration()V} holds no task constructor call,
 * {@code runConfiguration()V} creates the task once through the measured
 * {@code (Ljava/util/List;Lnet/minecraft/core/LayeredRegistryAccess;)V} constructor, and
 * {@code handlePong(ServerboundPongPacket)} calls {@code runConfiguration()V}. The handler body (it reads {@code
 * this.server} and the one argument) needs no change — like in vanilla it receives the {@code List<KnownPack>} built
 * from the resource manager's packs and returns the filtered list. The selector becomes {@code runConfiguration()V}
 * and the {@code @At} target the merged constructor; {@code ordinal = 0} already picks the single call.
 *
 * <p>{@code -Dforbric.fabricResourceLoader=off} leaves the mixin as written.
 */
public final class FabricResourceLoaderMixinAdapter {
	/** {@code off} leaves the anchor as written. */
	public static final String PROPERTY = "forbric.fabricResourceLoader";

	private static final String MIXIN = "net/fabricmc/fabric/mixin/resource/loader/ServerConfigurationNetworkHandlerMixin";
	private static final String TARGET = "net/minecraft/server/network/ServerConfigurationPacketListenerImpl";
	private static final String HANDLER = "filterKnownPacks";
	private static final String HANDLER_DESC = "(Ljava/util/List;)Ljava/util/List;";
	private static final String MODIFY_ARG = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
	private static final String GROUP = "Lorg/spongepowered/asm/mixin/injection/Group;";
	private static final String START = "startConfiguration()V";
	private static final String RUN = "runConfiguration()V";
	private static final String PONG_DESC = "(Lnet/minecraft/network/protocol/common/ServerboundPongPacket;)V";
	private static final String TASK = "net/minecraft/server/network/config/SynchronizeRegistriesTask";
	private static final String YARN_TASK = "net/minecraft/server/network/SynchronizeRegistriesTask";
	private static final String TASK_DESC = "(Ljava/util/List;Lnet/minecraft/core/LayeredRegistryAccess;)V";
	private static final String YARN_TASK_DESC = "(Ljava/util/List;Lnet/minecraft/registry/CombinedDynamicRegistries;)V";
	private static final String AT_OLD = "L" + YARN_TASK + ";<init>" + YARN_TASK_DESC;
	private static final String AT_NEW = "L" + TASK + ";<init>" + TASK_DESC;

	private FabricResourceLoaderMixinAdapter() {
	}

	/** @return 1 when the anchor was moved, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;
		if (!MixinFit.mixinTargets(mixin).equals(List.of(TARGET))) return 0;
		ClassNode host = targets.apply(TARGET);
		if (host == null || host.methods == null || mixin.methods == null) return 0;

		MethodNode start = method(host, "startConfiguration", "()V");
		MethodNode run = method(host, "runConfiguration", "()V");
		MethodNode pong = method(host, "handlePong", PONG_DESC);
		if (start == null || run == null || pong == null) return 0;
		// The task constructor moved out of startConfiguration into runConfiguration, which handlePong reaches.
		if (taskRefs(start) != 0) return 0;
		if (calls(run, TASK, "<init>", TASK_DESC) != 1) return 0;
		if (news(run, TASK) != 1) return 0;
		if (calls(pong, TARGET, "runConfiguration", "()V") != 1) return 0;

		MethodNode handler = method(mixin, HANDLER, HANDLER_DESC);
		if (handler == null) return 0;
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null || !MODIFY_ARG.equals(injector.desc)) return 0;
		if (annotation(handler, GROUP) != null) return 0;
		if (!MixinFit.stringList(MixinFit.value(injector, "method")).equals(List.of(START))) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE".equals(MixinFit.value(at, "value"))) return 0;
		Object ordinal = MixinFit.value(at, "ordinal");
		if (ordinal != null && !Integer.valueOf(0).equals(ordinal)) return 0;
		Object target = MixinFit.value(at, "target");
		if (!AT_OLD.equals(target) && !AT_NEW.equals(target)) return 0;

		set(injector, "method", new ArrayList<>(List.of(RUN)));
		set(at, "target", AT_NEW);
		ForbricLog.info("[Forbric/Mixin] %s: %s moved from %s to %s and now modifies the %s constructor call -"
				+ " NeoForge split configuration so the task is built in runConfiguration()V (reached from handlePong)",
				mixin.name.replace('/', '.'), HANDLER, START, RUN, TASK.replace('/', '.'));
		return 1;
	}

	private static int calls(MethodNode body, String owner, String name, String desc) {
		int count = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
					&& call.desc.equals(desc)) {
				count++;
			}
		}
		return count;
	}

	private static int news(MethodNode body, String type) {
		int count = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof TypeInsnNode node && node.getOpcode() == Opcodes.NEW && node.desc.equals(type)) {
				count++;
			}
		}
		return count;
	}

	/** Any reference to the registries-sync task (constructor call or NEW of either the yarn or merged name). */
	private static int taskRefs(MethodNode body) {
		int count = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof MethodInsnNode call
					&& (call.owner.equals(TASK) || call.owner.equals(YARN_TASK))) count++;
			if (insn instanceof TypeInsnNode node && node.getOpcode() == Opcodes.NEW
					&& (node.desc.equals(TASK) || node.desc.equals(YARN_TASK))) count++;
		}
		return count;
	}

	private static AnnotationNode annotation(MethodNode method, String desc) {
		if (method.visibleAnnotations != null) {
			for (AnnotationNode a : method.visibleAnnotations) if (desc.equals(a.desc)) return a;
		}
		if (method.invisibleAnnotations != null) {
			for (AnnotationNode a : method.invisibleAnnotations) if (desc.equals(a.desc)) return a;
		}
		return null;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode method : owner.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	private static void set(AnnotationNode annotation, String key, Object value) {
		for (int i = 0; i < annotation.values.size(); i += 2) {
			if (key.equals(annotation.values.get(i))) {
				annotation.values.set(i + 1, value);
				return;
			}
		}
		annotation.values.add(key);
		annotation.values.add(value);
	}
}

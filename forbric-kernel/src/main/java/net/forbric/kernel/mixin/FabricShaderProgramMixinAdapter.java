/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Drops fabric-rendering-v1's dead {@code ShaderProgramMixin.modifyId} on the merged base.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) and against the remapped guest jar:
 * <ul>
 * <li>Fabric's handler wraps vanilla Yarn's {@code Identifier.ofVanilla(Ljava/lang/String;)} call inside
 * {@code ShaderInstance(ResourceProvider, String, VertexFormat)} and, when {@code this instanceof
 * FabricShaderProgram}, returns {@code FabricShaderProgram.rewriteAsId(id, this.name)} so a registered core shader
 * keeps its namespace. The merged base's 3-arg constructor is a two-line delegate — {@code this(provider,
 * ResourceLocation.parse(name), format)} — the {@code withDefaultNamespace} call is gone, and the merged
 * {@code ResourceLocation.parse(String)} splits on {@code ':'} with a {@code minecraft} default, so a namespaced id
 * (what {@code FabricShaderProgram}'s constructor hands over as {@code id.toString()}) survives unchanged and a plain
 * name still lands in {@code minecraft}. The rewrite {@code modifyId} performed is therefore already the merged
 * behaviour.
 * <li>A {@code @WrapOperation} on that argument would have to call the handler before the {@code invokespecial
 * <init>} that follows the {@code parse} call, i.e. on an uninitialized {@code this}: measured earlier as
 * {@code java.lang.VerifyError: Bad type on operand stack … Type uninitializedThis …} (client crash
 * {@code crash-2026-12-18_06.38.59-client.txt}). {@code this.name} is also only assigned in the 4-arg constructor
 * (offset 70, after {@code super}), so a handler that ran there would read {@code null}.
 * </ul>
 *
 * <p>The handler is unreferenced by the rest of the mixin and its {@code @Shadow name} field has no other reader, so
 * this adapter removes the handler method and the now-dead shadow field. {@code
 * -Dforbric.fabricShaderProgram=off} leaves the mixin as fabric-api wrote it.
 */
public final class FabricShaderProgramMixinAdapter {
	/** {@code off} leaves the handler in place. */
	public static final String PROPERTY = "forbric.fabricShaderProgram";

	static final String MIXIN =
			"net/fabricmc/fabric/mixin/client/rendering/shader/ShaderProgramMixin";
	static final String TARGET = "net/minecraft/client/renderer/ShaderInstance";
	static final String LOCATION = "net/minecraft/resources/ResourceLocation";

	static final String WRAP_OPERATION =
			"Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	static final String HANDLER = "modifyId";
	static final String HANDLER_DESC = "(Ljava/lang/String;Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)"
			+ "Lnet/minecraft/resources/ResourceLocation;";
	static final String SHADOW_FIELD = "name";
	static final String SHADOW_FIELD_DESC = "Ljava/lang/String;";

	static final String CTOR3 = "<init>(Lnet/minecraft/server/packs/resources/ResourceProvider;"
			+ "Ljava/lang/String;Lcom/mojang/blaze3d/vertex/VertexFormat;)V";
	static final String CTOR4 = "<init>(Lnet/minecraft/server/packs/resources/ResourceProvider;"
			+ "Lnet/minecraft/resources/ResourceLocation;Lcom/mojang/blaze3d/vertex/VertexFormat;)V";

	static final String YARN_OF_VANILLA =
			"Lnet/minecraft/util/Identifier;ofVanilla(Ljava/lang/String;)Lnet/minecraft/util/Identifier;";
	static final String MOJ_WITH_DEFAULT = "L" + LOCATION
			+ ";withDefaultNamespace(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;";
	static final String MOJ_PARSE = "L" + LOCATION
			+ ";parse(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;";

	private FabricShaderProgramMixinAdapter() {
	}

	/** @return 1 when the handler was dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name) || mixin.methods == null) return 0;
		ClassNode host = targets.apply(TARGET);
		if (host == null || host.methods == null || host.fields == null) return 0;

		MethodNode ctor3 = null;
		MethodNode ctor4 = null;
		for (MethodNode m : host.methods) {
			if (CTOR3.equals(m.name + m.desc)) ctor3 = m;
			else if (CTOR4.equals(m.name + m.desc)) ctor4 = m;
		}
		if (ctor3 == null || ctor4 == null) return 0;

		// Proof on the host: the 3-arg constructor hands the name to ResourceLocation.parse before the this-call.
		boolean nameField = false;
		for (FieldNode f : host.fields) {
			if (SHADOW_FIELD.equals(f.name) && SHADOW_FIELD_DESC.equals(f.desc)) nameField = true;
		}
		if (!nameField) return 0;

		int withDefault = 0;
		int ofVanilla = 0;
		int parse = 0;
		boolean parseBeforeInit = false;
		boolean initialized = false;
		boolean thisCallAfterParse = false;
		for (AbstractInsnNode insn : ctor3.instructions) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			String spelled = "L" + call.owner + ";" + call.name + call.desc;
			if (MOJ_WITH_DEFAULT.equals(spelled)) withDefault++;
			else if (YARN_OF_VANILLA.equals(spelled)) ofVanilla++;
			if ("<init>".equals(call.name)) {
				if (!initialized) {
					initialized = true;
					if (parseBeforeInit && call.getOpcode() == Opcodes.INVOKESPECIAL
							&& TARGET.equals(call.owner) && CTOR4.equals("<init>" + call.desc)) {
						thisCallAfterParse = true;
					}
				}
				continue;
			}
			if (MOJ_PARSE.equals(spelled)) {
				parse++;
				if (!initialized) parseBeforeInit = true;
			}
		}
		if (withDefault != 0 || ofVanilla != 0 || parse != 1 || !parseBeforeInit || !thisCallAfterParse) return 0;

		// Proof on the mixin: modifyId is the handler we expect, and nothing else in the class calls it.
		MethodNode handler = null;
		for (MethodNode m : mixin.methods) {
			if (HANDLER.equals(m.name) && HANDLER_DESC.equals(m.desc)) {
				handler = m;
				break;
			}
		}
		if (handler == null) return 0;
		List<AnnotationNode> visible = handler.visibleAnnotations;
		List<AnnotationNode> invisible = handler.invisibleAnnotations;
		AnnotationNode wrap = null;
		int wraps = 0;
		if (visible != null) {
			for (AnnotationNode a : visible) {
				if (WRAP_OPERATION.equals(a.desc)) {
					wrap = a;
					wraps++;
				}
			}
		}
		if (invisible != null) {
			for (AnnotationNode a : invisible) if (WRAP_OPERATION.equals(a.desc)) wraps++;
		}
		if (wraps != 1 || wrap == null) return 0;
		if (!MixinFit.stringList(MixinFit.value(wrap, "method")).equals(List.of(CTOR3))) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(wrap);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.getFirst();
		if (!"INVOKE".equals(String.valueOf(MixinFit.value(at, "value")))) return 0;
		if (MixinFit.value(at, "ordinal") != null) return 0;
		Object target = MixinFit.value(at, "target");
		String spelled = target instanceof String s ? s : null;
		String answered = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_OF_VANILLA);
		boolean targetOk = YARN_OF_VANILLA.equals(spelled) || MOJ_WITH_DEFAULT.equals(spelled)
				|| (answered != null && answered.equals(spelled));
		if (!targetOk) return 0;

		for (MethodNode m : mixin.methods) {
			if (m == handler || m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof MethodInsnNode call && HANDLER.equals(call.name) && HANDLER_DESC.equals(call.desc)) {
					return 0;
				}
			}
		}

		visible.remove(wrap);
		mixin.methods.remove(handler);

		// The @Shadow name field had no other reader in this mixin; drop it so no shadow obligation is left behind.
		boolean fieldUsed = false;
		for (MethodNode m : mixin.methods) {
			if (m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof FieldInsnNode f && MIXIN.equals(f.owner) && SHADOW_FIELD.equals(f.name)
						&& SHADOW_FIELD_DESC.equals(f.desc)) {
					fieldUsed = true;
				}
			}
		}
		if (!fieldUsed && mixin.fields != null) {
			mixin.fields.removeIf(f -> SHADOW_FIELD.equals(f.name) && SHADOW_FIELD_DESC.equals(f.desc));
		}

		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": modifyId dropped - the merged ShaderInstance(ResourceProvider, String, VertexFormat) constructor "
				+ "passes the name through ResourceLocation.parse(id) before the this-call, which already keeps a "
				+ "namespaced id (what FabricShaderProgram hands over as id.toString()) and defaults a plain name to "
				+ "minecraft; wrapping that argument would call the handler on an uninitialized instance (VerifyError "
				+ "measured) and read this.name before the 4-arg constructor assigns it");
		return 1;
	}
}

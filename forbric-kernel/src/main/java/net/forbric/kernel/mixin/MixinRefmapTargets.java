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

import java.util.List;
import java.util.function.BiFunction;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Gives the fit check the same selectors Mixin will resolve at apply time.
 *
 * <p>A Fabric mixin is compiled with Yarn selectors in its annotations and a refmap beside it; at apply time Mixin
 * replaces {@code @Inject.method} and {@code @At.target} strings through that refmap before it looks for anchors.
 * The guest-jar rewrite also writes the merged names into the refmap values, so the guest's own refmap is the exact
 * map from authored spelling to the merged base's spelling. MixinFit, however, reads the annotation strings straight
 * from the class. On 1.21.1 that made eight fabric-resource-loader-v0 mixins read "applies only partially" while
 * their refmap rows name the merged member they actually bind to (for example the field redirect on
 * {@code DedicatedServerProperties.<init>} whose authored key is {@code DataConfiguration.SAFE_MODE} and whose
 * refmap value is {@code WorldDataConfiguration.DEFAULT}).
 *
 * <p>This helper is a judging view only. It walks each method's annotations, resolves injector {@code method}
 * selectors and {@code @At.target} strings through the supplied answer, and returns rewritten class bytes when any
 * selector changed; otherwise it returns the input array unchanged. Mixin still receives the original class bytes
 * and performs the real remap itself.
 */
final class MixinRefmapTargets {
	private static final String INJECTION = "Lorg/spongepowered/asm/mixin/injection/";
	private static final String EXTRAS = "Lcom/llamalad7/mixinextras/";

	private MixinRefmapTargets() {
	}

	static byte[] asLoaded(byte[] classBytes, BiFunction<String, String, String> answer) {
		ClassNode node = new ClassNode();
		new ClassReader(classBytes).accept(node, 0);
		String mixinName = node.name;
		boolean[] changed = {false};
		for (MethodNode method : node.methods) {
			changed[0] |= rewrite(method.visibleAnnotations, mixinName, answer);
			changed[0] |= rewrite(method.invisibleAnnotations, mixinName, answer);
		}
		if (!changed[0]) return classBytes;
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	private static boolean rewrite(List<AnnotationNode> annotations, String mixinName,
			BiFunction<String, String, String> answer) {
		if (annotations == null) return false;
		boolean changed = false;
		for (AnnotationNode annotation : annotations) changed |= rewrite(annotation, mixinName, answer);
		return changed;
	}

	private static boolean rewrite(AnnotationNode annotation, String mixinName,
			BiFunction<String, String, String> answer) {
		if (annotation.values == null) return false;
		boolean injector = annotation.desc.startsWith(INJECTION) || annotation.desc.startsWith(EXTRAS);
		boolean at = annotation.desc.endsWith("/At;");
		boolean changed = false;
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			String key = String.valueOf(annotation.values.get(i));
			Object value = annotation.values.get(i + 1);
			if ((injector && "method".equals(key)) || (at && "target".equals(key))) {
				Object mapped = resolveSelectors(value, mixinName, answer);
				if (mapped != null) {
					annotation.values.set(i + 1, mapped);
					changed = true;
				}
			} else {
				changed |= rewriteNested(value, mixinName, answer);
			}
		}
		return changed;
	}

	private static boolean rewriteNested(Object value, String mixinName, BiFunction<String, String, String> answer) {
		if (value instanceof AnnotationNode nested) return rewrite(nested, mixinName, answer);
		if (!(value instanceof List<?> list)) return false;
		boolean changed = false;
		for (Object item : list) {
			if (item instanceof AnnotationNode nested) changed |= rewrite(nested, mixinName, answer);
		}
		return changed;
	}

	/**
	 * Returns the replacement value for one selector field, or {@code null} when nothing changed. A list is
	 * changed in place and returned; a single String is immutable, so the caller stores the returned value back in
	 * the annotation.
	 */
	@SuppressWarnings("unchecked")
	private static Object resolveSelectors(Object value, String mixinName,
			BiFunction<String, String, String> answer) {
		if (value instanceof String selector) {
			String mapped = answer.apply(mixinName, selector);
			return mapped == null || mapped.equals(selector) ? null : mapped;
		}
		if (!(value instanceof List<?>)) return null;
		List<Object> selectors = (List<Object>) value;
		boolean changed = false;
		for (int i = 0; i < selectors.size(); i++) {
			if (!(selectors.get(i) instanceof String selector)) continue;
			String mapped = answer.apply(mixinName, selector);
			if (mapped != null && !mapped.equals(selector)) {
				selectors.set(i, mapped);
				changed = true;
			}
		}
		return changed ? value : null;
	}
}

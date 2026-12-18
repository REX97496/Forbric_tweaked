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

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ForbricClassLoaderResourcesTest {
	@TempDir Path temporary;

	@Test void aJarReachableFromParentAndOwnedURLsIsEnumeratedOnce() throws Exception {
		Path jar = jar("copies.jar", "oshi.properties");
		try (URLClassLoader parent = new URLClassLoader(new URL[] {jar.toUri().toURL()}, getClass().getClassLoader());
			 ForbricClassLoader game = new ForbricClassLoader(new URL[] {jar.toUri().toURL()}, parent)) {
			List<URL> found = Collections.list(game.getResources("oshi.properties"));
			assertEquals(1, found.size(), "the same jar on the parent classpath and in the owned list must be listed once: " + found);
		}
	}

	@Test void resourcesFromDifferentJarsStayDistinct() throws Exception {
		Path parentJar = jar("parent.jar", "probe.properties");
		Path ownedJar = jar("owned.jar", "probe.properties");
		try (URLClassLoader parent = new URLClassLoader(new URL[] {parentJar.toUri().toURL()}, getClass().getClassLoader());
			 ForbricClassLoader game = new ForbricClassLoader(new URL[] {ownedJar.toUri().toURL()}, parent)) {
			List<URL> found = Collections.list(game.getResources("probe.properties"));
			assertEquals(2, found.size(), "distinct jars carrying the same resource name are not duplicates: " + found);
		}
	}

	private Path jar(String name, String resource) throws Exception {
		Path jar = temporary.resolve(name);
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
			out.putNextEntry(new ZipEntry(resource));
			out.write("probe=1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
			out.closeEntry();
		}
		return jar;
	}
}

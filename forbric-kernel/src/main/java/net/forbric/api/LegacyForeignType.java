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

package net.forbric.api;

/**
 * Forge-family names that only one era's carrier still declares, kept apart from {@link ForeignType}.
 *
 * <p>{@code ForeignType} is validated by {@code ForeignTypeCarrierTest} against the staged 26.2 carriers, where
 * MinecraftForge's EventBus 6 names ({@code EventPriority}, {@code IEventBus}) and NeoForge's
 * {@code LogicalSidedProvider} no longer exist. The shared kernel still resolves and transforms 1.21.1 code paths
 * by name, so those legacy spellings live here instead of being written out twice in kernel sources.
 */
public enum LegacyForeignType {
	EVENT_PRIORITY("net.minecraftforge.eventbus.api.EventPriority", "net.neoforged.bus.api.EventPriority"),
	I_EVENT_BUS("net.minecraftforge.eventbus.api.IEventBus", "net.neoforged.bus.api.IEventBus"),
	LOGICAL_SIDED_PROVIDER("net.minecraftforge.common.util.LogicalSidedProvider",
			"net.neoforged.neoforge.common.util.LogicalSidedProvider");

	private final String forge;
	private final String neoforge;

	LegacyForeignType(String forge, String neoforge) {
		this.forge = forge;
		this.neoforge = neoforge;
	}

	/** The binary (dotted) name in {@code ecosystem}, or {@code null} for {@link Ecosystem#FABRIC}. */
	public String binary(Ecosystem ecosystem) {
		return switch (ecosystem) {
			case FORGE -> forge;
			case NEOFORGE -> neoforge;
			case FABRIC -> null;
		};
	}

	/** The internal (slash) name in {@code ecosystem}, for ASM. */
	public String internal(Ecosystem ecosystem) {
		String binary = binary(ecosystem);
		return binary == null ? null : binary.replace('.', '/');
	}
}

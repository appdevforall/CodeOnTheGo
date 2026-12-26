package org.appdevforall.codeonthego.plugins.services;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Registry through which plugins contribute tools to the IDE's AI agent.
 *
 * <p>
 * The registry itself is implemented by the plugin that owns the agent (ai-core) and published under this type in {@link SharedServices}; the host defines the contract only. A contributing plugin resolves the registry on {@code activate()}, registers a {@link ToolSource}, and unregisters on {@code deactivate()} -- the same lifecycle a model backend follows with {@link LlmInferenceService#registerBackend}. When the agent plugin is not installed the lookup returns null and a provider registers nothing, which is the same clean degradation the backends already rely on.
 *
 * <p>
 * Values crossing this boundary must be JDK types ({@code String}, {@code Boolean}, {@code Integer}, {@code Double}, {@code List}, {@code Map}). Each plugin is loaded by its own class loader with the host as parent, so a class packaged in one {@code .cgp} is not resolvable from another; only types loaded by the host -- this interface and the JDK -- are common ground. A type duplicated into each plugin instead compiles cleanly and then fails on device with {@code ClassCastException}, because each loader defines its own copy.
 *
 * <p>
 * Every member here is an interface rather than a value class on purpose: {@code plugin-api} is additive-only, and adding a property to a class removes the constructor signature already-published plugins were built against. Java {@code default} methods let this contract grow without touching an implementor. The cost is a small concrete class on each side. New optional behaviour for a {@link ToolSource} comes instead as an interface extending it -- {@link StatusReportingToolSource}, {@link GroupedToolSource} -- because a provider built earlier may already declare an unrelated method a default of that name would be taken for.
 */
public interface ToolSourceRegistry {

	/**
	 * Contract revision, bumped whenever a member is added here.
	 *
	 * <p>
	 * It marks the revision, it does not negotiate one: javac inlines a constant into every class that reads it, so a plugin carries the value it compiled against and the host its own, and neither can read the other's. Nothing enforces compatibility either: a plugin states the IDE version it needs in {@code plugin.min_ide_version}, which the loader records and the Plugin Manager shows, but the IDE does not compare it with its own version at install, so on an older IDE a member added after it fails at the call with {@code NoSuchMethodError}.
	 */
	int CONTRACT_VERSION = 2;

	/**
	 * Adds a listener told whenever what {@link #getToolSources} describes changes: a source registers or unregisters, or a provider calls {@link #notifyToolsChanged} or {@link #notifyToolSourceStatusChanged}. Adding a listener already added has no effect.
	 *
	 * <p>
	 * Defaults to doing nothing, which is what an agent plugin built before contract 2 provides: its consumers are never notified, and must read {@link #getToolSources} when they need it.
	 *
	 * @param listener
	 *            the listener to add (must not be null)
	 */
	default void addToolSourceListener(@NonNull ToolSourceListener listener) {}

	/**
	 * Gets every registered source, in registration order.
	 *
	 * @return the registered sources (never null)
	 */
	@NonNull
	List<ToolSource> getToolSources();

	/**
	 * Signals that a provider's tool list has changed and must be read again -- an MCP server connected, a user toggled a tool off. The agent re-reads {@link ToolSource#listTools} and {@link GroupedToolSource#getToolGroups} and rebuilds whatever it derives from them.
	 *
	 * @param providerId
	 *            the {@link ToolSource#getProviderId} whose tools changed; unknown ids are ignored
	 */
	void notifyToolsChanged(@NonNull String providerId);

	/**
	 * Signals that a provider's health has changed and must be read again -- an MCP server went unreachable, or came back. Consumers re-read {@link StatusReportingToolSource#getStatus} and the status of each {@link GroupedToolSource#getToolGroups}; the tool list is not re-read, and listeners hear {@link ToolSourceListener#onToolSourceStatusChanged}.
	 *
	 * <p>
	 * Defaults to doing nothing, which is what an agent plugin built before contract 2 provides.
	 *
	 * @param providerId
	 *            the {@link ToolSource#getProviderId} whose status changed; unknown ids are ignored
	 */
	default void notifyToolSourceStatusChanged(@NonNull String providerId) {}

	/**
	 * Adds a source's tools to the agent, replacing any source already registered under the same {@link ToolSource#getProviderId}. Re-registration is how a provider recovers after the agent plugin restarts.
	 *
	 * @param source
	 *            the source to register (must not be null)
	 */
	void registerToolSource(@NonNull ToolSource source);

	/**
	 * Removes a listener previously passed to {@link #addToolSourceListener}; it is not called again once this returns. A listener that is not added is ignored.
	 *
	 * <p>
	 * Defaults to doing nothing, matching {@link #addToolSourceListener}.
	 *
	 * @param listener
	 *            the listener to remove (must not be null)
	 */
	default void removeToolSourceListener(@NonNull ToolSourceListener listener) {}

	/**
	 * Removes a source previously passed to {@link #registerToolSource}, matched by instance identity rather than by id, so a provider id a second plugin happens to reuse does not remove the first plugin's source.
	 *
	 * <p>
	 * Identity is not proof of ownership and this is not a trust boundary between plugins: {@link #getToolSources} hands every caller the registered instances, and {@link #registerToolSource} replaces whatever is registered under the same id. What keeps a plugin out of the agent is not installing it.
	 *
	 * @param source
	 *            the source to remove; a source that is not registered is ignored
	 */
	void unregisterToolSource(@NonNull ToolSource source);

	/**
	 * A {@link ToolSource} that divides its tools into groups -- one per MCP server, say -- so a consumer can present each separately. A source that does not implement this is one unit, presented by {@link ToolSource#getDisplayName}.
	 */
	interface GroupedToolSource extends ToolSource {

		/**
		 * Gets the groups this source divides its tools into. Read with {@link #listTools}, on registration and after {@link ToolSourceRegistry#notifyToolsChanged}, and again after {@link ToolSourceRegistry#notifyToolSourceStatusChanged}, so a group's status may be a snapshot; must be cheap and must not block on the network.
		 *
		 * @return the groups, in presentation order (never null)
		 */
		@NonNull
		List<ToolGroup> getToolGroups();
	}

	/**
	 * A {@link ToolSource} that reports its health. A source that does not implement this is read as {@link CapabilityStatus#AVAILABLE}.
	 */
	interface StatusReportingToolSource extends ToolSource {

		/**
		 * Gets this source's health as a whole. For a {@link GroupedToolSource}, each {@link ToolGroup#getStatus} is the finer answer; this one summarises them.
		 *
		 * <p>
		 * Must be cheap and non-blocking: answer from state the source already holds, never by probing a server or waiting on I/O. Consumers call it on the UI thread every time they redraw; learning the state is the source's own background work, and {@link ToolSourceRegistry#notifyToolSourceStatusChanged} is how it reports a change.
		 *
		 * @return the status (never null)
		 */
		@NonNull
		CapabilityStatus getStatus();

		/**
		 * Gets one user-facing sentence explaining a {@link #getStatus} other than {@link CapabilityStatus#AVAILABLE}. Same cheap, non-blocking rule as {@link #getStatus}.
		 *
		 * @return the reason, or null when the status is {@link CapabilityStatus#AVAILABLE} or there is nothing to add
		 */
		@Nullable
		String getStatusMessage();
	}

	/**
	 * A named subset of one {@link GroupedToolSource}'s tools, presented on its own -- for example the tools of one MCP server.
	 *
	 * <p>
	 * A group may name no tools: a server that is configured but unreachable offers none, and keeping its group with a {@link CapabilityStatus#DEGRADED} status is how it stays visible instead of disappearing.
	 */
	interface ToolGroup {

		/**
		 * Gets the human-readable group name, for example the server's name.
		 *
		 * @return the display name (never null)
		 */
		@NonNull
		String getDisplayName();

		/**
		 * Gets this group's stable identity, unique within its source.
		 *
		 * @return the group identifier (never null)
		 */
		@NonNull
		String getId();

		/**
		 * Gets this group's health. Same cheap, non-blocking rule as {@link StatusReportingToolSource#getStatus}.
		 *
		 * <p>
		 * Defaults to {@link CapabilityStatus#AVAILABLE}.
		 *
		 * @return the status (never null)
		 */
		@NonNull
		default CapabilityStatus getStatus() {
			return CapabilityStatus.AVAILABLE;
		}

		/**
		 * Gets one user-facing sentence explaining a {@link #getStatus} other than {@link CapabilityStatus#AVAILABLE}. Same cheap, non-blocking rule as {@link StatusReportingToolSource#getStatus}.
		 *
		 * <p>
		 * Defaults to null.
		 *
		 * @return the reason, or null when the status is {@link CapabilityStatus#AVAILABLE} or there is nothing to add
		 */
		@Nullable
		default String getStatusMessage() {
			return null;
		}

		/**
		 * Gets the {@link ToolSpec#getName} of each tool in this group. Every name is one {@link ToolSource#listTools} also returns.
		 *
		 * @return the tool names (never null; empty when the group currently offers none)
		 */
		@NonNull
		List<String> getToolNames();
	}

	/**
	 * One call to a tool, constructed by the agent.
	 */
	interface ToolInvocation {

		/**
		 * Gets the arguments, keyed by schema property name.
		 *
		 * <p>
		 * The registry implementation must hand each source a copy holding JDK value types only ({@code String}, {@code Boolean}, {@code Integer}, {@code Double}, {@code List}, {@code Map}), recursively -- a value of any other type is rejected or coerced before the call is dispatched, never passed through. Two obligations follow from the class loader split: an object defined by the agent's loader is not resolvable from a source's, and a map shared across the boundary would let either side mutate what the other reads.
		 *
		 * @return the arguments (never null; empty when the tool takes none)
		 */
		@NonNull
		Map<String, Object> getArguments();

		/**
		 * Gets the identifier of this call for the lifetime of the run; the key for {@link ToolSource#cancel}.
		 *
		 * @return the call identifier (never null)
		 */
		@NonNull
		String getCallId();

		/**
		 * Gets the absolute path of the open project's root.
		 *
		 * @return the project root, or null when no project is open
		 */
		@Nullable
		default String getProjectRoot() {
			return null;
		}

		/**
		 * Gets the tool's own {@link ToolSpec#getName}, without the agent's namespace prefix.
		 *
		 * @return the tool name (never null)
		 */
		@NonNull
		String getToolName();
	}

	/**
	 * The result of one call.
	 *
	 * <p>
	 * A failing outcome must say why. When {@link #isSuccess} returns false, at least one of {@link #getErrorMessage} and {@link #getOutput} has to carry the detail -- the message for the user, the output for the model. Both is better; neither leaves the model with an unexplained refusal, which it retries.
	 */
	interface ToolOutcome {

		/**
		 * Gets one user-facing sentence explaining a failure.
		 *
		 * @return the error message, or null when {@link #isSuccess} is true or the failure is already explained by {@link #getOutput}
		 */
		@Nullable
		default String getErrorMessage() {
			return null;
		}

		/**
		 * Gets the result as text for the model. The agent truncates it, so put the answer first.
		 *
		 * @return the output (never null)
		 */
		@NonNull
		String getOutput();

		/**
		 * Checks whether the tool did what was asked. A false outcome is reported to the model.
		 *
		 * @return true if the call succeeded, false otherwise
		 */
		boolean isSuccess();
	}

	/**
	 * A plugin's contribution of one or more agent tools.
	 *
	 * <p>
	 * Implementations must not throw across this boundary: the agent treats a throwing source as absent, so a failing {@code .cgp} costs the user its tools rather than the whole agent.
	 */
	interface ToolSource {

		/**
		 * Best-effort cancellation of an in-flight {@link #invoke}, matched by {@link ToolInvocation#getCallId}. Called when the user stops the agent run.
		 *
		 * <p>
		 * Best-effort covers how much work is undone, not whether the future settles: the {@link CompletableFuture} that {@code invoke} returned must still reach a terminal state. Complete it exceptionally with a {@link java.util.concurrent.CancellationException} once the work stops, or normally if it had already finished when the cancel arrived. A future left pending strands the agent's continuation until its own timeout fires.
		 *
		 * @param callId
		 *            the call to cancel; unknown ids are ignored
		 */
		default void cancel(@NonNull String callId) {}

		/**
		 * Gets the human-readable source name, shown wherever tool provenance is surfaced.
		 *
		 * @return the display name (never null)
		 */
		@NonNull
		String getDisplayName();

		/**
		 * Gets this source's stable identity, conventionally the contributing plugin's {@code plugin.id}.
		 *
		 * @return the provider identifier (never null)
		 */
		@NonNull
		String getProviderId();

		/**
		 * Runs one tool. Must return promptly and complete the future off the caller's thread; the agent awaits it and never blocks the UI thread on it.
		 *
		 * @param invocation
		 *            the call to run (must not be null)
		 * @return a future that completes with the outcome (never null)
		 */
		@NonNull
		CompletableFuture<ToolOutcome> invoke(@NonNull ToolInvocation invocation);

		/**
		 * Gets the tools currently offered. Called on registration and after {@link ToolSourceRegistry#notifyToolsChanged}; must be cheap and must not block on the network.
		 *
		 * @return the tools this source offers (never null)
		 */
		@NonNull
		List<ToolSpec> listTools();
	}

	/**
	 * Told when the registered sources, their tools, or their status change; a status change has its own callback, so a listener need not re-read the tool list for it. Implemented by a consumer -- the agent's own UI, say -- not by a tool provider.
	 *
	 * <p>
	 * The registry calls it synchronously on whichever thread made the change, never while holding its own lock, so the listener may call back into the registry. It must return promptly and hop to its own thread for anything slow, including UI work. An exception it throws is caught and does not reach the provider or the other listeners.
	 */
	interface ToolSourceListener {

		/**
		 * Called after a source registered, unregistered, or called {@link ToolSourceRegistry#notifyToolsChanged}. Re-read {@link ToolSourceRegistry#getToolSources}; when the provider has unregistered, its id is no longer among them.
		 *
		 * @param providerId
		 *            the {@link ToolSource#getProviderId} that changed (never null)
		 */
		void onToolSourcesChanged(@NonNull String providerId);

		/**
		 * Called after a provider reported a health change through {@link ToolSourceRegistry#notifyToolSourceStatusChanged}. Its tools are unchanged: re-read only {@link StatusReportingToolSource#getStatus} and {@link GroupedToolSource#getToolGroups}, whose groups may be snapshots.
		 *
		 * <p>
		 * Defaults to {@link #onToolSourcesChanged}, for a listener that re-reads everything either way.
		 *
		 * @param providerId
		 *            the {@link ToolSource#getProviderId} whose status changed (never null)
		 */
		default void onToolSourceStatusChanged(@NonNull String providerId) {
			onToolSourcesChanged(providerId);
		}
	}

	/**
	 * One tool a {@link ToolSource} offers.
	 */
	interface ToolSpec {

		/**
		 * Gets what the tool does, in one or two sentences -- this reaches the model's prompt.
		 *
		 * @return the description (never null)
		 */
		@NonNull
		String getDescription();

		/**
		 * Gets this tool's name, unique within its source. The agent namespaces it before exposing it to the model.
		 *
		 * @return the tool name (never null)
		 */
		@NonNull
		String getName();

		/**
		 * Gets the JSON schema for the arguments: a JSON Schema object -- {@code "type": "object"} with {@code "properties"} and {@code "required"} -- expressed in the JDK value types {@link ToolInvocation#getArguments} accepts, so it needs no conversion on the way to a model.
		 *
		 * @return the parameter schema; empty means untyped, flat string arguments, which is what the current tool-call protocol supports
		 */
		@NonNull
		default Map<String, Object> getParametersSchema() {
			return Collections.emptyMap();
		}

		/**
		 * Checks whether the tool is free of side effects, allowing the agent to run it concurrently.
		 *
		 * @return true if the tool only reads, false otherwise
		 */
		default boolean isReadOnly() {
			return false;
		}

		/**
		 * Checks whether the user must approve each call.
		 *
		 * <p>
		 * Defaults to true, inverted relative to the agent's own tools: those are contained by the agent's path guard before a handler runs, while a tool contributed by a third party -- or proxied from a remote server -- is contained by nothing. The safe default is to ask.
		 *
		 * @return true if each call needs user approval, false otherwise
		 */
		default boolean requiresApproval() {
			return true;
		}
	}
}

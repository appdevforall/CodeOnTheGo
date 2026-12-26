/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.lsp.java;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.File;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerService;
import org.appdevforall.codeonthego.projects.IProjectManager;
import org.appdevforall.codeonthego.projects.api.ModuleProject;
import org.appdevforall.codeonthego.projects.models.ArtifactScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Provides {@link JavaCompilerService} instances for different {@link ModuleProject}s.
 *
 * @author Akash Yadav
 */
public class JavaCompilerProvider {
	private static final Logger logger = LoggerFactory.getLogger(JavaCompilerProvider.class);
	private static JavaCompilerProvider sInstance;

	// The last language server created. A shut-down server stays set until the next one replaces it,
	// so lookups after shutdown get nothing instead of compilers that nothing would destroy.
	private static volatile Lifecycle sLifecycle;

	/**
	 * The compiler for {@code file}, per {@link #get(ModuleProject, Path)}, or null when no module holds it or it is outside every source directory of its module's selected variant.
	 */
	@Nullable
	public static JavaCompilerService forFile(@NonNull File file) {
		return forFile(file.toPath());
	}

	/** See {@link #forFile(File)}. */
	@Nullable
	public static JavaCompilerService forFile(@NonNull Path file) {
		return throughLifecycle(() -> {
			final ModuleProject module = IProjectManager.getInstance().findModuleForFile(file, false);
			final ArtifactScope scope = module == null ? null : module.artifactScopeOf(file);
			return scope == null ? null : getInstance().forModule(module, scope);
		}, () -> null);
	}

	/**
	 * {@link #forFile(Path)} for the main thread: null as well when the compilers aren't ready, instead of waiting for a reset or running one there. See {@link Lifecycle#lookupIfReady}.
	 */
	@Nullable
	public static JavaCompilerService forFileIfReady(@NonNull Path file) {
		return ifReady(() -> {
			final ModuleProject module = IProjectManager.getInstance().findModuleForFile(file, false);
			final ArtifactScope scope = module == null ? null : module.artifactScopeOf(file);
			return scope == null ? null : getInstance().forModule(module, scope);
		});
	}

	/** The compiler for {@code module}'s main sources. Use {@link #get(ModuleProject, Path)} for a file that may be a test. */
	@NonNull
	public static JavaCompilerService get(ModuleProject module) {
		return throughLifecycle(
				() -> JavaCompilerProvider.getInstance().forModule(module, ArtifactScope.Main.INSTANCE),
				() -> JavaCompilerService.NO_MODULE_COMPILER);
	}

	/** See {@link #get(ModuleProject, Path)}. */
	@NonNull
	public static JavaCompilerService get(@NonNull ModuleProject module, @NonNull File file) {
		return get(module, file.toPath());
	}

	/**
	 * The compiler for the scope of {@code module} that holds {@code file}, or the no-module compiler when {@code file} is outside every source directory of the selected variant; callers that would analyze such a file must check {@link ModuleProject#artifactScopeOf(Path)} first.
	 */
	@NonNull
	public static JavaCompilerService get(@NonNull ModuleProject module, @NonNull Path file) {
		return throughLifecycle(() -> {
			final ArtifactScope scope = module.artifactScopeOf(file);
			if (scope == null) {
				return JavaCompilerService.NO_MODULE_COMPILER;
			}
			return JavaCompilerProvider.getInstance().forModule(module, scope);
		}, () -> JavaCompilerService.NO_MODULE_COMPILER);
	}

	/**
	 * {@link #get(ModuleProject, Path)} for the main thread: null when the compilers aren't ready, instead of waiting for a reset or running one there. See {@link Lifecycle#lookupIfReady}.
	 */
	@Nullable
	public static JavaCompilerService getIfReady(@NonNull ModuleProject module, @NonNull Path file) {
		return ifReady(() -> {
			final ArtifactScope scope = module.artifactScopeOf(file);
			if (scope == null) {
				return JavaCompilerService.NO_MODULE_COMPILER;
			}
			return JavaCompilerProvider.getInstance().forModule(module, scope);
		});
	}

	public static JavaCompilerProvider getInstance() {
		if (sInstance == null) {
			sInstance = new JavaCompilerProvider();
		}

		return sInstance;
	}

	public static void setLifecycle(@Nullable Lifecycle lifecycle) {
		sLifecycle = lifecycle;
	}

	@Nullable
	private static <T> T ifReady(@NonNull Supplier<T> lookup) {
		final Lifecycle lifecycle = sLifecycle;
		return lifecycle == null ? lookup.get() : lifecycle.lookupIfReady(lookup, () -> null);
	}

	private static <T> T throughLifecycle(@NonNull Supplier<T> lookup, @NonNull Supplier<T> whenClosed) {
		final Lifecycle lifecycle = sLifecycle;
		return lifecycle == null ? lookup.get() : lifecycle.lookup(lookup, whenClosed);
	}

	// One compiler per module and test scope: each compiles against its own source path and classpath.
	private final Map<Key, JavaCompilerService> mCompilers = new ConcurrentHashMap<>();

	private JavaCompilerProvider() {}

	// TODO This currently destroys all the compiler instances
	// We must have a method to destroy only the required instance in
	// JavaLanguageServer.handleFailure(LSPFailure)
	public synchronized void destroy() {
		for (final JavaCompilerService compiler : mCompilers.values()) {
			compiler.destroy();
		}
		mCompilers.clear();
	}

	/**
	 * Iterate over all available {@link JavaCompilerService} instances to perform given {@code action} function and return the result of the function.
	 *
	 * @param action
	 *            The function to consume the {@link JavaCompilerService} instances and produce a result. The function can return {@code null} to indicate that no result was produced for the provided element. If the function returns a non-null value, the iteration is stopped and the non-null result is returned. If the function returns {@code null} for all elements, then {@code null} is returned.
	 * @return The result of the action.
	 * @param <T>
	 *            The type of the result produced by the given function.
	 */
	@Nullable
	public synchronized <T> T find(Function<JavaCompilerService, T> action) {
		logger.debug("find from {} compiler services", mCompilers.size());
		for (JavaCompilerService service : mCompilers.values()) {
			final var result = action.apply(service);
			if (result != null) {
				return result;
			}
		}
		return null;
	}

	/** The compiler for {@code module}'s {@code scope} sources. */
	@NonNull
	public synchronized JavaCompilerService forModule(ModuleProject module, @NonNull ArtifactScope scope) {
		// A module instance is set to the compiler only in case the project is initialized or
		// this method was called with other module instance.
		final Key key = new Key(module, scope);
		final JavaCompilerService cached = mCompilers.get(key);
		if (cached != null && cached.getModule() != null) {
			return cached;
		}

		final JavaCompilerService newInstance = new JavaCompilerService(module, scope);
		mCompilers.put(key, newInstance);

		return newInstance;
	}

	/** Invalidates the cached compiles of {@code module}'s other scopes that read {@code changed}'s sources. */
	public void invalidateScopesSeeing(@NonNull ModuleProject module, @NonNull ArtifactScope changed) {
		mCompilers.forEach((key, compiler) -> {
			if (key.module() == module && !key.scope().equals(changed) && key.scope().sees(changed)) {
				compiler.invalidateCompile();
			}
		});
	}

	/**
	 * The language server's compiler lifecycle, which every static lookup here goes through, so code actions, the debugger and edit handlers get compilers the same way the server does (ADFA-7498).
	 */
	public interface Lifecycle {
		/**
		 * Runs {@code lookup} after the project's deferred reset, under the lifecycle lock, so a concurrent reset or shutdown cannot destroy the compilers in between. Returns {@code whenClosed}'s value instead after shutdown, or when the reset fails.
		 */
		<T> T lookup(@NonNull Supplier<T> lookup, @NonNull Supplier<T> whenClosed);

		/**
		 * Like {@link #lookup}, for the main thread: never waits for the lock and never runs the reset. Returns {@code whenNotReady}'s value instead when the lock is held, a reset is pending or running, or after shutdown.
		 */
		<T> T lookupIfReady(@NonNull Supplier<T> lookup, @NonNull Supplier<T> whenNotReady);
	}

	private record Key(ModuleProject module, @NonNull ArtifactScope scope) {}
}

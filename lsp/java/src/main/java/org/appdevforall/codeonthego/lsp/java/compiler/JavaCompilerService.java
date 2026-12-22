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

package org.appdevforall.codeonthego.lsp.java.compiler;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.util.Pair;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdkx.tools.Diagnostic;
import jdkx.tools.JavaFileObject;
import jdkx.tools.StandardLocation;
import openjdk.source.tree.CompilationUnitTree;
import openjdk.source.tree.MethodTree;
import openjdk.source.util.SourcePositions;
import openjdk.source.util.TreePath;
import openjdk.source.util.Trees;
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent;
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent;
import org.appdevforall.codeonthego.javac.services.compiler.ReusableCompiler;
import org.appdevforall.codeonthego.javac.services.compiler.ReusableCompiler;
import org.appdevforall.codeonthego.javac.services.partial.CompilationInfo;
import org.appdevforall.codeonthego.javac.services.partial.CompilationInfo;
import org.appdevforall.codeonthego.javac.services.partial.PartialReparser;
import org.appdevforall.codeonthego.javac.services.partial.PartialReparser;
import org.appdevforall.codeonthego.javac.services.partial.PartialReparserImpl;
import org.appdevforall.codeonthego.javac.services.partial.PartialReparserImpl;
import org.appdevforall.codeonthego.lsp.java.CompilationCancellationException;
import org.appdevforall.codeonthego.lsp.java.models.CompilationRequest;
import org.appdevforall.codeonthego.lsp.java.models.CompilationRequest;
import org.appdevforall.codeonthego.lsp.java.models.PartialReparseRequest;
import org.appdevforall.codeonthego.lsp.java.models.PartialReparseRequest;
import org.appdevforall.codeonthego.lsp.java.parser.ParseTask;
import org.appdevforall.codeonthego.lsp.java.parser.ParseTask;
import org.appdevforall.codeonthego.lsp.java.parser.Parser;
import org.appdevforall.codeonthego.lsp.java.parser.Parser;
import org.appdevforall.codeonthego.lsp.java.utils.Extractors;
import org.appdevforall.codeonthego.lsp.java.utils.Extractors;
import org.appdevforall.codeonthego.lsp.java.visitors.FindTypeDeclarations;
import org.appdevforall.codeonthego.lsp.java.visitors.FindTypeDeclarations;
import org.appdevforall.codeonthego.models.Position;
import org.appdevforall.codeonthego.models.Position;
import org.appdevforall.codeonthego.models.Range;
import org.appdevforall.codeonthego.models.Range;
import org.appdevforall.codeonthego.projects.FileManager;
import org.appdevforall.codeonthego.projects.FileManager;
import org.appdevforall.codeonthego.projects.api.AndroidModule;
import org.appdevforall.codeonthego.projects.api.AndroidModule;
import org.appdevforall.codeonthego.projects.api.ModuleProject;
import org.appdevforall.codeonthego.projects.api.ModuleProject;
import org.appdevforall.codeonthego.projects.models.ArtifactScope;
import org.appdevforall.codeonthego.projects.models.ArtifactScope;
import org.appdevforall.codeonthego.projects.util.BootClasspathProvider;
import org.appdevforall.codeonthego.projects.util.BootClasspathProvider;
import org.appdevforall.codeonthego.projects.util.StringSearch;
import org.appdevforall.codeonthego.projects.util.StringSearch;
import org.appdevforall.codeonthego.utils.Cache;
import org.appdevforall.codeonthego.utils.Cache;
import org.appdevforall.codeonthego.utils.Environment;
import org.appdevforall.codeonthego.utils.Environment;
import org.appdevforall.codeonthego.utils.SourceClassTrie;
import org.appdevforall.codeonthego.utils.SourceClassTrie;
import org.appdevforall.codeonthego.utils.StopWatch;
import org.appdevforall.codeonthego.utils.StopWatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JavaCompilerService implements CompilerProvider {

	public static final JavaCompilerService NO_MODULE_COMPILER = new JavaCompilerService(null);
	private static final Cache<String, Boolean> cacheContainsWord = new Cache<>();
	private static final Cache<Void, List<String>> cacheContainsType = new Cache<>();
	private static final Logger LOG = LoggerFactory.getLogger(JavaCompilerService.class);
	protected final List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
	protected final Map<JavaFileObject, Long> cachedModified = new HashMap<>();
	protected final Cache<Void, List<String>> cacheFileImports = new Cache<>();
	// Holds the file manager's lock, shared with every compiler for this module and scope (ADFA-7537).
	protected final SynchronizedTask synchronizedTask;
	protected final SourceFileManager fileManager;
	protected final ModuleProject module;
	@NonNull
	protected final ArtifactScope scope;
	private final ClasspathTypeLookup types;
	public ReusableCompiler compiler = new JCReusableCompiler();
	protected Set<String> bootClasspathClasses = BootClasspathProvider.getTopLevelClasses(
			Collections.singleton(Environment.ANDROID_JAR.getAbsolutePath()));
	private CompileBatch cachedCompile;
	private int changeDelta = 0;
	private volatile boolean stale = false;

	private Position lastReparsePosition = Position.NONE;
	private Position newCursorPosition = Position.NONE;

	// The module project must not be null
	// It is marked as nullable just for some special cases like tests
	public JavaCompilerService(@Nullable ModuleProject module) {
		this(module, ArtifactScope.Main.INSTANCE);
	}

	/** A compiler for {@code module}'s {@code scope} sources. */
	public JavaCompilerService(@Nullable ModuleProject module, @NonNull ArtifactScope scope) {
		this.module = module;
		this.scope = scope;
		if (module == null) {
			this.fileManager = SourceFileManager.NO_MODULE;
		} else {
			this.fileManager = SourceFileManager.forModule(module, scope);
			this.bootClasspathClasses = Collections.unmodifiableSet(getBootclasspathClasses());
		}
		this.synchronizedTask = new SynchronizedTask(this.fileManager.compileLock());
		this.synchronizedTask.setOnJavacAbort(this::discardAbortedCompile);
		this.types = ClasspathTypeLookup.forModule(module, scope, () -> this.bootClasspathClasses);
	}

	@VisibleForTesting
	JavaCompilerService(
			@Nullable ModuleProject module,
			SourceFileManager fileManager,
			Set<String> bootClasspathClasses,
			ClasspathTypeLookup types) {
		this(module, ArtifactScope.Main.INSTANCE, fileManager, bootClasspathClasses, types);
	}

	private JavaCompilerService(
			@Nullable ModuleProject module,
			@NonNull ArtifactScope scope,
			SourceFileManager fileManager,
			Set<String> bootClasspathClasses,
			ClasspathTypeLookup types) {
		this.module = module;
		this.scope = scope;
		this.fileManager = fileManager;
		this.synchronizedTask = new SynchronizedTask(fileManager.compileLock());
		this.synchronizedTask.setOnJavacAbort(this::discardAbortedCompile);
		this.bootClasspathClasses = bootClasspathClasses;
		this.types = types;
	}

	/**
	 * Returns the packages and top-level classes of the module's compile classpath, or {@code null} without a module.
	 *
	 * <p>
	 * Use the result for one request only. Its lookups block on the class index's disk I/O, so never call them on the main thread.
	 */
	@Nullable
	public ClasspathPackages classpathPackages() {
		return types.classpathPackages();
	}

	public synchronized void close() {
		if (cachedCompile != null) {
			cachedCompile.close();
			cachedCompile.borrow.close();
		}
	}

	@Override
	public SynchronizedTask compile(final CompilationRequest request) {
		return compileBatch(request);
	}

	public JavaCompilerService copy() {
		final JavaCompilerService compiler = new JavaCompilerService(
				this.module, this.scope, this.fileManager, this.bootClasspathClasses, this.types);
		compiler.cachedCompile = null;
		compiler.newCursorPosition = Position.NONE;
		compiler.lastReparsePosition = Position.NONE;
		compiler.changeDelta = 0;
		compiler.compiler = new ReusableCompiler();
		compiler.diagnostics.clear();
		compiler.cachedModified.clear();
		return compiler;
	}

	/**
	 * Releases this compiler's cached compile. Never waits for another compiler's compile: shutdown calls this and must not block (ILanguageServer.shutdown), so while another compiler on the shared file manager holds the lock, the teardown runs on a thread of its own once the lock is free.
	 */
	public void destroy() {
		final ReentrantLock lock = fileManager.compileLock();
		if (lock.tryLock()) {
			try {
				synchronizedTask.post(this::tearDown);
			} finally {
				lock.unlock();
			}
			return;
		}

		final Thread deferred = new Thread(this::tearDownWhenFree, "JavaCompilerTeardown");
		deferred.setDaemon(true);
		deferred.start();
	}

	@Override
	public Optional<JavaFileObject> findAnywhere(String className) {
		Path fromSource = findTypeDeclaration(className);
		if (fromSource != NOT_FOUND) {
			return Optional.of(new SourceFileObject(fromSource));
		}
		return Optional.empty();
	}

	/**
	 * Returns the qualified names of the top-level classes whose simple name is exactly {@code simpleName} that a file in {@code importingPackage} may import.
	 *
	 * <p>
	 * Blocks on the class index's disk I/O, so never call it on the main thread.
	 */
	public List<String> findImportableQualifiedNames(String simpleName, String importingPackage) {
		return types.findImportableQualifiedNames(simpleName, importingPackage);
	}

	@Override
	public Path[] findMemberReferences(String className, String memberName) {
		List<Path> candidates = new ArrayList<>();
		List<SourceClassTrie.SourceNode> sourceNodes = module != null ? getSourceClasses().allSources() : Collections.emptyList();
		for (SourceClassTrie.SourceNode node : sourceNodes) {
			final Path path = node.getFile();
			if (containsWord(path, memberName)) {
				candidates.add(path);
			}
		}
		return candidates.toArray(new Path[0]);
	}

	@Override
	public Path findTypeDeclaration(String className) {
		Path fastFind = findPublicTypeDeclaration(className);
		if (fastFind != NOT_FOUND) {
			return fastFind;
		}
		// In principle, the slow path can be skipped in many cases.
		// If we're spending a lot of time in findTypeDeclaration, this would be a good
		// optimization.
		String packageName = Extractors.packageName(className);
		String simpleName = Extractors.simpleName(className);
		List<SourceClassTrie.SourceNode> classes = module != null ? module.listClassesFromSourceDirs(packageName, scope) : Collections.emptyList();
		for (SourceClassTrie.SourceNode node : classes) {
			final Path path = node.getFile();
			if (containsWord(path, simpleName) && containsType(path, className)) {
				return path;
			}
		}
		return NOT_FOUND;
	}

	/**
	 * Returns the qualified names of top-level classes whose simple name starts with {@code partial}, ignoring case: up to {@code limitPerSource} from each of the sources, the classpath and the boot classpath, exact simple-name matches first.
	 *
	 * <p>
	 * Blocks on the class index's disk I/O, so never call it on the main thread. See {@link ClasspathTypeLookup#findTypeNamesMatching} for why the limit is per source.
	 */
	public List<String> findTypeNamesMatching(String partial, int limitPerSource) {
		return types.findTypeNamesMatching(partial, limitPerSource);
	}

	@Override
	public Path[] findTypeReferences(String className) {
		String packageName = Extractors.packageName(className);
		String simpleName = Extractors.simpleName(className);
		List<Path> candidates = new ArrayList<>();
		List<SourceClassTrie.SourceNode> sourceNodes = module != null ? getSourceClasses().allSources() : Collections.emptyList();
		for (SourceClassTrie.SourceNode node : sourceNodes) {
			final Path path = node.getFile();
			if (containsWord(path, packageName)
					&& containsImport(path, className)
					&& containsWord(path, simpleName)) {
				candidates.add(path);
			}
		}

		return candidates.toArray(new Path[0]);
	}

	public ModuleProject getModule() {
		return module;
	}

	/** The scope this compiler compiles. */
	@NonNull
	public ArtifactScope getScope() {
		return scope;
	}

	/** The Java source classes this compiler sees: main's, or main's plus its test scope's. Requires a module. */
	public SourceClassTrie getSourceClasses() {
		return module.javaSourceClasses(scope);
	}

	public SynchronizedTask getSynchronizedTask() {
		return synchronizedTask;
	}

	/**
	 * Makes the next request recompile. The cache only checks the requested files' timestamps, so it cannot see an edit to a source it merely reads, such as a main source a test reads. Only sets a flag: callers run per keystroke and must not wait on a compile in progress.
	 */
	public void invalidateCompile() {
		stale = true;
	}

	public void onDocumentChange(@NonNull DocumentChangeEvent event) {
		this.changeDelta += event.getChangeDelta();
		this.newCursorPosition = event.getChangeRange().getEnd();
	}

	@Override
	public TreeSet<String> packagePrivateTopLevelTypes(String packageName) {
		return new TreeSet<>();
	}

	@Override
	public ParseTask parse(JavaFileObject file) {
		Parser parser = Parser.parseJavaFileObject(file);
		return new ParseTask(parser.task, parser.root);
	}

	@Override
	public ParseTask parse(Path file) {
		Parser parser = Parser.parseFile(file);
		return new ParseTask(parser.task, parser.root);
	}

	/** Whether the next request recompiles regardless of the cache. */
	@VisibleForTesting
	boolean isStale() {
		return stale;
	}

	@Nullable
	private Pair<Range, TreePath> binarySearchCurrentMethod(
			@NonNull final List<Pair<Range, TreePath>> positions, final long cursor) {
		int left = 0;
		int right = positions.size() - 1;
		while (left <= right) {
			int mid = (left + right) / 2;
			final Pair<Range, TreePath> method = positions.get(mid);
			final Range range = method.first;
			final int startIndex = range.getStart().requireIndex();
			final int endIndex = range.getEnd().requireIndex();

			if (cursor < startIndex) {
				right = mid - 1;
			} else if (cursor > endIndex) {
				left = mid + 1;
			} else {
				return method;
			}
		}
		return null;
	}

	private SynchronizedTask compileBatch(CompilationRequest request) {
		synchronizedTask.post(
				() -> {
					if (stale) {
						// Cleared first, so an invalidation during this compile marks it stale again.
						stale = false;
						recompile(request);
					} else if (needsCompilation(request.sources)) {
						reparseOrRecompile(request);
					} else {
						LOG.info("...using cached compile");
					}
					synchronizedTask.setTask(new CompileTask(cachedCompile, diagnostics));
				});

		return synchronizedTask;
	}

	private boolean containsImport(Path file, String className) {
		String packageName = Extractors.packageName(className);
		if (packageNameOrEmpty(file).equals(packageName)) {
			return true;
		}
		String star = packageName + ".*";
		for (String i : readImports(file)) {
			if (i.equals(className) || i.equals(star)) {
				return true;
			}
		}
		return false;
	}

	private boolean containsType(Path file, String className) {
		if (cacheContainsType.needs(file, null)) {
			CompilationUnitTree root = parse(file).root;
			List<String> types = new ArrayList<>();
			new FindTypeDeclarations().scan(root, types);
			cacheContainsType.load(file, null, types);
		}
		return cacheContainsType.get(file, null).contains(className);
	}

	private boolean containsWord(Path file, String word) {
		if (cacheContainsWord.needs(file, word)) {
			cacheContainsWord.load(file, word, StringSearch.containsWord(file, word));
		}
		return cacheContainsWord.get(file, word);
	}

	/**
	 * Runs under the compile lock when javac aborts (a cancel, say) inside {@link SynchronizedTask#get} or {@link SynchronizedTask#run}: the cached compile may be half-attributed, and its context half-updated, so neither may be reused.
	 */
	private void discardAbortedCompile() {
		stale = true;
		compiler = new JCReusableCompiler();
	}

	private Path findPublicTypeDeclaration(String className) {
		JavaFileObject source;
		// A miss in the module's sources falls through to the shared JavacFileManager, so take its lock.
		try {
			fileManager.compileLock().lockInterruptibly();
		} catch (InterruptedException e) {
			throw new CompilationCancellationException(e);
		}
		try {
			source = fileManager.getJavaFileForInput(
					StandardLocation.SOURCE_PATH, className, JavaFileObject.Kind.SOURCE);
		} catch (IOException e) {
			throw new RuntimeException(e);
		} finally {
			fileManager.compileLock().unlock();
		}
		if (source == null) {
			return NOT_FOUND;
		}
		if (!source.toUri().getScheme().equals("file")) {
			return NOT_FOUND;
		}
		Path file = Paths.get(source.toUri());
		if (!containsType(file, className)) {
			return NOT_FOUND;
		}
		return file;
	}

	private Set<String> getBootclasspathClasses() {
		if (module != null && module instanceof AndroidModule) {
			final List<String> classpaths = new ArrayList<>(((AndroidModule) module)
					.getBootClassPathsList());
			BootClasspathProvider.update(classpaths);
			this.bootClasspathClasses = Collections.unmodifiableSet(BootClasspathProvider.getTopLevelClasses(classpaths));
		}
		return bootClasspathClasses;
	}

	private boolean isChangeValidForReparse() {
		return this.lastReparsePosition == Position.NONE
				|| (this.newCursorPosition != Position.NONE
						&& this.lastReparsePosition.getLine() == this.newCursorPosition.getLine());
	}

	private void loadImports(Path file) {
		List<String> list = new ArrayList<>();
		Pattern importClass = Pattern.compile("^import +([\\w.]+\\.\\w+);");
		Pattern importStar = Pattern.compile("^import +([\\w.]+\\.\\*);");
		try (BufferedReader lines = FileManager.INSTANCE.getReader(file)) {
			for (String line = lines.readLine(); line != null; line = lines.readLine()) {
				// If we reach a class declaration, stop looking for imports
				// TODO This could be a little more specific
				if (line.contains("class")) {
					break;
				}
				// import foo.bar.Doh;
				Matcher matchesClass = importClass.matcher(line);
				if (matchesClass.matches()) {
					list.add(matchesClass.group(1));
				}
				// import foo.bar.*
				Matcher matchesStar = importStar.matcher(line);
				if (matchesStar.matches()) {
					list.add(matchesStar.group(1));
				}
			}
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		cacheFileImports.load(file, null, list);
	}

	private boolean needsCompilation(Collection<? extends JavaFileObject> sources) {
		if (cachedModified.size() != sources.size()) {
			return true;
		}
		for (JavaFileObject f : sources) {
			if (!cachedModified.containsKey(f)) {
				return true;
			}

			final Long modified = cachedModified.get(f);
			if (modified != null && f.getLastModified() != modified) {
				return true;
			}
		}
		return false;
	}

	private boolean needsRecompilation(final CompilationRequest request) {
		return this.cachedCompile == null
				|| this.cachedCompile.closed;
		// || request.partialRequest == null
		// || request.partialRequest.cursor < 0
		// || !isChangeValidForReparse()
		// || request.sources.size() != 1; // Cannot perform a reparse if there are multiple files
	}

	private String packageNameOrEmpty(Path file) {
		return module != null ? module.packageNameOrEmpty(file, scope) : "";
	}

	private CompileBatch performCompilation(CompilationRequest request) {
		final Collection<? extends JavaFileObject> sources = request.sources;
		if (sources.isEmpty()) {
			throw new RuntimeException("empty sources");
		}

		CompileBatch firstAttempt = new CompileBatch(this, sources, request);
		Set<Path> addFiles = firstAttempt.needsAdditionalSources();

		if (addFiles.isEmpty()) {
			return firstAttempt;
		}

		// If the compiler needs additional source files that contain package-private files
		LOG.info("...need to recompile with {}", addFiles);
		firstAttempt.close();
		firstAttempt.borrow.close();

		List<JavaFileObject> moreSources = new ArrayList<>(sources);
		for (Path add : addFiles) {
			moreSources.add(new SourceFileObject(add));
		}

		return new CompileBatch(this, moreSources, request);
	}

	private List<String> readImports(Path file) {
		if (cacheFileImports.needs(file, null)) {
			loadImports(file);
		}
		return cacheFileImports.get(file, null);
	}

	private synchronized void recompile(CompilationRequest request) {
		try {
			try {
				close();
			} finally {
				// Forget the closed batch first: if closing it or this compile throws (it is cancelled, say), the
				// next request for the same unchanged files must recompile, not be handed the closed batch.
				this.cachedCompile = null;
				cachedModified.clear();
			}
			this.cachedCompile = performCompilation(request);
		} catch (Throwable e) {
			// The failed compile may still hold the compiler's borrow, and an abort (a cancel) can leave javac's
			// context half-updated, as can closing a batch an abort interrupted: start the next compile on a
			// fresh compiler.
			compiler = new JCReusableCompiler();
			throw e;
		}
		this.changeDelta = 0;
		updateModificationCache(request);
	}

	private synchronized void reparseOrRecompile(CompilationRequest request) {
		// if (needsRecompilation(request)) {
		// LOG.warn("Cannot reparse. Recompilation is required");
		recompile(request);
		// } else {
		// LOG.debug("Trying to perform a reparse...");
		// tryReparse(request);
		// }
	}

	private void tearDown() {
		close();
		cachedCompile = null;
		cachedModified.clear();
		compiler = new ReusableCompiler();
	}

	private void tearDownWhenFree() {
		try {
			synchronizedTask.post(this::tearDown);
		} catch (Throwable ignored) {
			// SynchronizedTask.post has logged it. Uncaught, it would end the process.
		}
	}

	private void tryReparse(@NonNull final CompilationRequest request) {

		// Satisfy lint
		final PartialReparseRequest partialRequest = request.partialRequest;
		Objects.requireNonNull(partialRequest);

		final StopWatch watch = new StopWatch("Method reparse");
		final File file = new File(request.sources.iterator().next().toUri());
		final String path = file.getAbsolutePath();
		final List<Pair<Range, TreePath>> positions = this.cachedCompile.methodPositions.get(path);
		if (positions == null) {
			LOG.warn("Cannot perform reparse. No method positions found.");
			recompile(request);
			return;
		}

		final Pair<Range, TreePath> currentMethod = binarySearchCurrentMethod(positions, partialRequest.cursor);
		if (currentMethod == null) {
			LOG.warn("Cannot perform reparse. Unable to find current method");
			recompile(request);
			return;
		} else {
			watch.lapFromLast("Found method at cursor position");
		}

		final MethodTree methodTree = (MethodTree) currentMethod.second.getLeaf();
		LOG.debug("Trying to reparse method: {}", methodTree.getName());

		final CompilationInfo info = new CompilationInfo(
				cachedCompile.task, cachedCompile.diagnosticListener, cachedCompile.roots.get(0));
		watch.setLastLap(System.currentTimeMillis());
		final SourcePositions sourcePositions = Trees.instance(cachedCompile.task).getSourcePositions();
		final int start = (int) sourcePositions.getStartPosition(info.cu, methodTree.getBody());
		final int end = (int) sourcePositions.getEndPosition(info.cu, methodTree.getBody()) + this.changeDelta;

		if (start < 0 || end < 0 || start > end || end >= partialRequest.contents.length()) {
			LOG.warn(
					"Cannot reparse. Invalid change delta. end: {} changeDelta: {} content.length: {}",
					end,
					this.changeDelta,
					partialRequest.contents.length());
			recompile(request);
			return;
		}

		watch.lapFromLast("Found start and end positions of current method");
		final PartialReparser reparser = new PartialReparserImpl();

		final String newBody = partialRequest.contents.substring(start, end);
		final boolean reparsed = reparser.reparseMethod(info, currentMethod.second, newBody, partialRequest.contents);
		if (!reparsed) {
			LOG.error("Failed to reparse");
			recompile(request);
			return;
		}

		watch.log();
		LOG.info("Successfully reparsed method: {}", methodTree.getName());
		updateModificationCache(request);
		cachedCompile.updatePositions(info.cu, true);
		this.changeDelta = 0;
		this.lastReparsePosition = this.newCursorPosition;
	}

	private void updateModificationCache(final CompilationRequest request) {
		cachedModified.clear();
		for (JavaFileObject f : request.sources) {
			cachedModified.put(f, f.getLastModified());
		}
	}
}

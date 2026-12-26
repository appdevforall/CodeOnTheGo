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

package org.appdevforall.codeonthego.tooling.api;

/**
 * Configuration options for the Gradle plugin.
 *
 * @author Akash Yadav
 */
public final class GradlePluginConfig {

	/**
	 * Property used by the Gradle plugin to determine whether the Gradle build includes JDWP (debugging) support. This is usually set when for builds which are intended to be launched in debug mode.
	 */
	public static final String PROPERTY_JDWP_ENABLED = "cotg.jdwp.enabled";

	/**
	 * Property used by the Gradle plugin to determine whether the final APK should be profileable (so it can be profiled with simpleperf via the shell). When {@code true}, the plugin ensures the merged manifest declares {@code <profileable android:shell="true"/>}.
	 */
	public static final String PROPERTY_PROFILEABLE_ENABLED = "cotg.profileable.enabled";

	/**
	 * Property used by the Gradle plugin to determine whether this build is a Quick Build proxy app build (ADFA-4128). When {@code true}, the plugin generates the proxy app shell: proxy activities from the merged manifest, the quick-build runtime dependency, and the class-openability transform.
	 */
	public static final String PROPERTY_QUICK_BUILD_ENABLED = "cotg.quickbuild.enabled";

	/**
	 * The path to the Quick Build runtime AAR file, injected into the proxy app like the LogSender AAR.
	 */
	public static final String PROPERTY_QUICK_BUILD_RUNTIME_AAR = "cotg.quickbuild.runtimeAar";

	/**
	 * The generation the host allocated for the proxy app baseline being built, from the same persistent per-project counter that numbers hot deploys. The plugin stamps it into the APK as an asset next to the baseline payload dex, so the runtime boots at this number instead of a constant 0. Unset means an older host: the plugin then stamps 0, which the runtime treats exactly like its pre-stamp baseline.
	 */
	public static final String PROPERTY_QUICK_BUILD_BASELINE_GENERATION = "cotg.quickbuild.baselineGeneration";

	/**
	 * Absolute path of the directory that receives the build's output instead of each project's {@code build/} (ADFA-4930). When set, the init script plugin points every project's build directory into it, so build output stays off the FUSE-backed project folder. Unset keeps Gradle's default.
	 */
	public static final String PROPERTY_BUILD_OUTPUT_DIR = "cotg.build.outputDir";

	/**
	 * Property to enable or disable <code>LogSender</code> in the project. Value can be <code>true</code> or <code>false</code>.
	 */
	public static final String PROPERTY_LOG_SENDER_ENABLED = "androidide.logsender.isEnabled";

	/**
	 * The path to the LogSender AAR file.
	 */
	public static final String PROPERTY_LOG_SENDER_AAR = "androidide.logsender.aar";

	/**
	 * Property, normally in the project's gradle.properties, that opts the project into the SQLite debugger (ADFA-7131). The debugger is added to debuggable variants only, and only when the value is <code>true</code>.
	 */
	public static final String PROPERTY_SQLITE_DEBUGGER_ENABLED = "cogo.sqliteDebugger";

	/**
	 * The path to the SQLite debugger AAR file, passed by Code on the Go like {@link #PROPERTY_LOG_SENDER_AAR}.
	 */
	public static final String PROPERTY_SQLITE_DEBUGGER_AAR = "androidide.sqliteDebugger.aar";

	/**
	 * The path to the AAR with the helpers the SQLite rewrite redirects to (ADFA-7138), passed by Code on the Go like {@link #PROPERTY_SQLITE_DEBUGGER_AAR}.
	 */
	public static final String PROPERTY_SQLITE_REWRITE_RUNTIME_AAR = "androidide.sqliteRewriteRuntime.aar";

	/**
	 * Property that adds the target runtime (self-attaching debugger support, ADFA-7162) to debuggable variants. Code on the Go sets it on Run and Debug builds, never on assemble or bundle. Value can be <code>true</code> or <code>false</code>.
	 */
	public static final String PROPERTY_TARGET_RUNTIME_ENABLED = "cotg.targetruntime.enabled";

	/**
	 * The path to the target runtime AAR file, passed by Code on the Go like {@link #PROPERTY_LOG_SENDER_AAR}.
	 */
	public static final String PROPERTY_TARGET_RUNTIME_AAR = "cotg.targetruntime.aar";

	/**
	 * Lowercase hex SHA-256 of the signing certificate of the CoGo that builds the app. The target runtime accepts calls only from a caller signed with it (ADFA-7162).
	 */
	public static final String PROPERTY_IDE_CERT = "cotg.ide.cert";

	/**
	 * Property that is set in tests to indicate that the plugin is being applied in a test environment.
	 * <p>
	 * <b>This is an internal property and should not be manually set by users.</b>
	 */
	public static final String _PROPERTY_IS_TEST_ENV = "androidide.plugins.internal.isTestEnv";

	/**
	 * Property that is set in tests to provide path to the local maven repository. If this property is empty, `null` or not set at all, the default maven local repository is used.
	 *
	 * <b>This is an internal property and should not be manually set by users.</b>
	 */
	public static final String _PROPERTY_MAVEN_LOCAL_REPOSITORY = "androidide.plugins.internal.mavenLocalRepositories";

	private GradlePluginConfig() {
		throw new UnsupportedOperationException("This class cannot be instantiated.");
	}
}

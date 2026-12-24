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

package org.adfa.constants

const val ANDROID_GRADLE_PLUGIN_VERSION = "9.3.1"
const val GRADLE_DISTRIBUTION_VERSION = "9.6.1"
const val KOTLIN_VERSION = "2.3.21"

// The Kotlin the bundled Gradle distribution carries in lib/. Quick Build links those jars, so this
// follows GRADLE_DISTRIBUTION_VERSION; KOTLIN_VERSION is what new projects are generated with.
const val GRADLE_DISTRIBUTION_KOTLIN_VERSION = "2.3.21"

val TARGET_SDK_VERSION = Sdk.Baklava
val COMPILE_SDK_VERSION = Sdk.Baklava
val COMPOSE_SDK_VERSION = Sdk.Baklava

const val JAVA_SOURCE_VERSION = "17"
const val JAVA_TARGET_VERSION = "17"

const val HOME_PATH = "home"
const val ANDROID_SDK_ZIP = "android-sdk.zip"

const val GRADLE_DISTRIBUTION_NAME = "gradle-$GRADLE_DISTRIBUTION_VERSION"
const val GRADLE_DISTRIBUTION_ARCHIVE_NAME = "$GRADLE_DISTRIBUTION_NAME-bin.zip"

// App-internal IDE data under files/home/ (matches SharedEnvironment.PROJECT_CACHE_DIR_NAME)
@Suppress("SdCardPath")
const val IDE_DATA_DIR_NAME = ".cg"

@Suppress("SdCardPath")
const val ANDROIDIDE_HOME = "/data/data/org.appdevforall.codeonthego/files/home/$IDE_DATA_DIR_NAME"

// Code On the Go gradle plugin
const val COGO_GRADLE_PLUGIN_NAME = "cogo-plugin"
const val COGO_GRADLE_PLUGIN_JAR_NAME = "$COGO_GRADLE_PLUGIN_NAME.jar"
const val COGO_GRADLE_PLUGIN_PATH = "$ANDROIDIDE_HOME/plugin"

// dists folder for gradle-<version>-bin.zip files
const val GRADLE_DISTRIBUTIONS_DIR = "$ANDROIDIDE_HOME/gradle-dists"


//ABI
const val V7_KEY = "v7"
const val V8_KEY = "v8"
const val ARM_KEY = "armeabi"

//Local maven repo
const val LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME = "localMvnRepository.zip"
const val LOCAL_MAVEN_CACHES_DEST = "$HOME_PATH/maven"
const val LOCAL_MAVEN_REPO_FOLDER_DEST = "localMvnRepository"

@Suppress("SdCardPath")
const val MAVEN_LOCAL_REPOSITORY = "/data/data/org.appdevforall.codeonthego/files/$LOCAL_MAVEN_CACHES_DEST/$LOCAL_MAVEN_REPO_FOLDER_DEST"

// Plugin maven-repo overlay (plugin-api + plugin-builder coordinates + marker)
const val PLUGIN_MAVEN_REPO_ZIP_NAME = "plugin-maven-repo.zip"
const val PLUGIN_MAVEN_REPO_ZIP_BR = "${PLUGIN_MAVEN_REPO_ZIP_NAME}.br"

// Tooltips
const val CONTENT_KEY = "CONTENT_KEY"
const val CONTENT_TITLE_KEY = "CONTENT_TITLE_KEY"

// Toml
const val TOML_FILE_NAME = "libs.versions.toml"

// Documentation
const val DOCUMENTATION_DB = "documentation.db"

const val LOGSENDER_AAR_NAME = "logsender.aar"

// The SQLite debugger AAR (ADFA-7131), injected into debug builds of apps built with CoGo
const val SQLITE_DEBUGGER_AAR_NAME = "sqlite-debugger.aar"

// The helpers the build-time android.database.sqlite -> requery rewrite redirects to (ADFA-7138),
// injected into every variant of apps built with CoGo that opted in
const val SQLITE_REWRITE_RUNTIME_AAR_NAME = "sqlite-rewrite-runtime.aar"
const val TARGET_RUNTIME_AAR_NAME = "target-runtime.aar"

// Generated Gradle Api Jar
const val GRADLE_API_NAME_JAR = "gradle-api-$GRADLE_DISTRIBUTION_VERSION.jar"
const val GRADLE_API_NAME_JAR_ZIP = "${GRADLE_API_NAME_JAR}.zip"
const val GRADLE_API_NAME_JAR_BR = "${GRADLE_API_NAME_JAR}.br"

// Templates archive
const val TEMPLATE_ARCHIVE_EXTENSION = "cgt"
const val TEMPLATE_CORE_ARCHIVE = "core.$TEMPLATE_ARCHIVE_EXTENSION"
const val TEMPLATE_CORE_ARCHIVE_BR = "${TEMPLATE_CORE_ARCHIVE}.br"

// Plugin archive
const val PLUGIN_ARCHIVE_EXTENSION = "cgp"

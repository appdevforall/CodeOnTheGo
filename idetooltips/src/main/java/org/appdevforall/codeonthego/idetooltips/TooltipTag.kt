package org.appdevforall.codeonthego.idetooltips

object TooltipTag {
	const val BUILD_VARIANT_SIDEBAR = "project.sidebar.buildvariants"
	const val CLOSE_PROJECT_SIDEBAR = "project.sidebar.closeproject"
	const val FILE_TREE_SIDEBAR = "project.sidebar.filetree"
	const val OUTLINE_SIDEBAR = "project.sidebar.outline"
	const val HELP_SIDEBAR = "project.help"
	const val PREFERENCES_SIDEBAR = "main.prefs"
	const val TERMINAL_SIDEBAR = "project.sidebar.terminal"
	const val EDITOR_TOOLBAR_CODE_ACTIONS = "editor.toolbar.codeactions"
	const val EDITOR_TOOLBAR_COPY = "editor.toolbar.copy"
	const val EDITOR_TOOLBAR_OUTPUT_COPY = "output.selection.copy"
	const val EDITOR_TOOLBAR_CUT = "editor.toolbar.cut"
	const val EDITOR_TOOLBAR_EXPAND_SELECTION = "editor.toolbar.expandselect"
	const val EDITOR_TOOLBAR_LONG_SELECT = "editor.toolbar.longselect"
	const val EDITOR_TOOLBAR_PASTE = "editor.toolbar.paste"
	const val EDITOR_TOOLBAR_SELECT_ALL = "editor.toolbar.selectall"
	const val EDITOR_TOOLBAR_OUTPUT_SELECT_ALL = "output.selection.selectall"
	const val EDITOR_TOOLBAR_FORMAT_CODE = "editor.toolbar.formatcode"
	const val EDITOR_TOOLBAR_HELP = "editor.toolbar.help"
	const val EDITOR_TOOLBAR_AI = "editor.toolbar.ai"
	const val PROJECT_APP_LOGS = "project.applogs"
	const val PROJECT_IDE_LOGS = "project.idelogs"
	const val PROJECT_SEARCH_RESULTS = "project.searchresults"
	const val PROJECT_DIAGNOSTICS = "project.diagnostics"
	const val PROJECT_AGENT = "project.agent"
	const val OUTPUT_CLEAR = "output.clear"
	const val OUTPUT_SHARE_EXTERNAL = "output.share.external"
	const val OUTPUT_SEARCH = "output.search"
	const val OUTPUT_FILTER = "output.filter"
	const val OUTPUT_WORD_WRAP = "output.wordwrap"
	const val OUTPUT_VIEW_OPTIONS = "output.viewoptions"
	const val PROJECT_BUILD_OUTPUT = "project.buildoutput"
	const val PROJECT_GRADLE_TASKS = "project.gradle.tasks"
	const val PROJECT_RUN_GRADLE_TASKS = "project.run.gradle.tasks"

	/**
	 * Tooltip tag for an individual Gradle task, derived from its task path.
	 * ":app:assembleDebug" -> "gradle.app:assembleDebug"; ":clean" -> "gradle.clean".
	 */
	fun gradleTaskTooltipTag(taskPath: String): String = "gradle." + taskPath.removePrefix(":")

	// Preferences - top level rows (Configure category and its screens)
	const val PREFS_TOP = "prefs.top"
	const val PREFS_GENERAL = "prefs.general"
	const val PREFS_EDITOR = "prefs.editor"
	const val PREFS_BUILD_RUN = "prefs.buildrun"
	const val PREFS_TERMUX = "prefs.termux"
	const val PREFS_GIT = "prefs.git"
	const val PREFS_SECURITY = "prefs.security"
	const val PREFS_PLUGIN_MANAGER = "prefs.pluginmanager"
	const val PREFS_ABOUT = "prefs.about"
	const val PREFS_DEVOPTIONS = "prefs.devoptions"

	// Preferences - General screen
	const val PREFS_GENERAL_UIMODE = "prefs.general.uimode"
	const val PREFS_GENERAL_LANGUAGE = "prefs.general.language"
	const val PREFS_GENERAL_OPENLAST = "prefs.general.openlast"
	const val PREFS_GENERAL_CONFIRMOPEN = "prefs.general.confirmopen"

	// Preferences - Editor screen (Common + Java categories)
	const val PREFS_EDITOR_FONTSIZE = "prefs.editor.fontsize"
	const val PREFS_EDITOR_TABSIZE = "prefs.editor.tabsize"
	const val PREFS_EDITOR_NONPRINTING = "prefs.editor.nonprinting"
	const val PREFS_EDITOR_NONPRINTING_LEADING = "prefs.editor.nonprinting.leading"
	const val PREFS_EDITOR_NONPRINTING_TRAILING = "prefs.editor.nonprinting.trailing"
	const val PREFS_EDITOR_NONPRINTING_INNER = "prefs.editor.nonprinting.inner"
	const val PREFS_EDITOR_NONPRINTING_EMPTYLINES = "prefs.editor.nonprinting.emptylines"
	const val PREFS_EDITOR_NONPRINTING_LINEBREAKS = "prefs.editor.nonprinting.linebreaks"
	const val PREFS_EDITOR_SOFTTAB = "prefs.editor.softtab"
	const val PREFS_EDITOR_WORDWRAP = "prefs.editor.wordwrap"
	const val PREFS_EDITOR_MAGNIFIER = "prefs.editor.magnifier"
	const val PREFS_EDITOR_WORDBOUNDARIES = "prefs.editor.wordboundaries"
	const val PREFS_EDITOR_MATCHCASE = "prefs.editor.matchcase"
	const val PREFS_EDITOR_DELETELINES = "prefs.editor.deletelines"
	const val PREFS_EDITOR_SMARTBACKSPACE = "prefs.editor.smartbackspace"
	const val PREFS_EDITOR_STICKYSCROLL = "prefs.editor.stickyscroll"
	const val PREFS_EDITOR_PINLINES = "prefs.editor.pinlines"
	const val PREFS_EDITOR_GOOGLESTYLE = "prefs.editor.googlestyle"

	// Preferences - Editor > XML formatting options screen
	const val PREFS_EDITOR_XML = "prefs.editor.xml"
	const val PREFS_XML_TRIMFINALNEWLINE = "prefs.xml.trimfinalnewline"
	const val PREFS_XML_INSERTFINALNEWLINE = "prefs.xml.insertfinalnewline"
	const val PREFS_XML_SPLITATTRIBUTES = "prefs.xml.splitattributes"
	const val PREFS_XML_JOINCDATALINES = "prefs.xml.joincdatalines"
	const val PREFS_XML_JOINCOMMENTLINES = "prefs.xml.joincommentlines"
	const val PREFS_XML_JOINCONTENTLINES = "prefs.xml.joincontentlines"
	const val PREFS_XML_SPACEBEFORECLOSE = "prefs.xml.spacebeforeclose"
	const val PREFS_XML_PRESERVEEMPTYCONTENT = "prefs.xml.preserveemptycontent"
	const val PREFS_XML_PRESERVEATTRIBUTES = "prefs.xml.preserveattributes"
	const val PREFS_XML_CLOSEBRACKET = "prefs.xml.closebracket"
	const val PREFS_XML_TRIMWHITESPACE = "prefs.xml.trimwhitespace"
	const val PREFS_XML_MAXLINEWIDTH = "prefs.xml.maxlinewidth"
	const val PREFS_XML_PRESERVENEWLINES = "prefs.xml.preservenewlines"
	const val PREFS_XML_SPLITATTRIBINDENT = "prefs.xml.splitattribindent"
	const val PREFS_XML_EMPTYELEMENTS = "prefs.xml.emptyelements"

	// Preferences - Build & Run screen
	const val PREFS_BUILDRUN_AUTOLAUNCH = "prefs.buildrun.autolaunch"
	const val PREFS_BUILDRUN_FLAGS = "prefs.buildrun.flags"
	const val PREFS_BUILDRUN_FLAGS_STACKTRACE = "prefs.buildrun.flags.stacktrace"
	const val PREFS_BUILDRUN_FLAGS_INFO = "prefs.buildrun.flags.info"
	const val PREFS_BUILDRUN_FLAGS_DEBUG = "prefs.buildrun.flags.debug"
	const val PREFS_BUILDRUN_FLAGS_SCAN = "prefs.buildrun.flags.scan"
	const val PREFS_BUILDRUN_FLAGS_WARNINGMODEALL = "prefs.buildrun.flags.warningmodeall"
	const val PREFS_BUILDRUN_FLAGS_BUILDCACHE = "prefs.buildrun.flags.buildcache"
	const val PREFS_BUILDRUN_FLAGS_OFFLINE = "prefs.buildrun.flags.offline"

	// Preferences - Terminal screen
	const val PREFS_TERMUX_LOGLEVEL = "prefs.termux.loglevel"
	const val PREFS_TERMUX_KEYLOGGING = "prefs.termux.keylogging"
	const val PREFS_TERMUX_CRASHREPORTS = "prefs.termux.crashreports"
	const val PREFS_TERMUX_SOFTKEYBOARD = "prefs.termux.softkeyboard"
	const val PREFS_TERMUX_NOHARDKEYBOARD = "prefs.termux.nohardkeyboard"
	const val PREFS_TERMUX_MARGIN = "prefs.termux.margin"

	// Preferences - Git screen
	const val PREFS_GIT_USERNAME = "prefs.git.username"
	const val PREFS_GIT_USEREMAIL = "prefs.git.useremail"
	const val PREFS_GIT_WATERMARK = "prefs.git.watermark"

	// Preferences - Developer options screen
	const val PREFS_DEVOPTIONS_DUMPLOGS = "prefs.devoptions.dumplogs"
	const val PREFS_DEVOPTIONS_LOGSENDER = "prefs.devoptions.logsender"

	// Plugin Manager screen
	// The screen-level Plugin Manager tooltip, still live: ADFA-4928's Compose rewrite shows it from
	// ManagerScreen and PluginManagerContent, anchored on the root view. This change replaced it with
	// the granular tags below and removed it; restoring it, because those two call sites are the only
	// plugin-manager tooltips that exist now and they are screen-level, which is what this tag means.
	const val PLUGIN_MANAGER = "plugin.manager"

	// Not attached to anything yet. ADFA-4928 replaced the Plugin Manager's View hierarchy with
	// Compose while this change was open, so the anchors these tagged -- the toolbar, the FAB, the
	// empty state, the list and its rows -- no longer exist. The tags and their seeded content are
	// kept because they are the half that survives a UI rewrite; wiring them to the Compose tree
	// needs Modifier.combinedClickable and a tooltip presentation that does not take an anchor View,
	// which is its own change (see the follow-up on ADFA-5088).
	const val PLUGIN_MANAGER_TOOLBAR = "plugin.manager.toolbar"
	const val PLUGIN_MANAGER_DOWNLOAD = "plugin.manager.download"
	const val PLUGIN_MANAGER_FAB_INSTALL = "plugin.manager.fab.install"
	const val PLUGIN_MANAGER_EMPTY_STATE = "plugin.manager.emptystate"
	const val PLUGIN_MANAGER_LIST = "plugin.manager.list"
	const val PLUGIN_MANAGER_ITEM = "plugin.manager.item"
	const val PLUGIN_MANAGER_ITEM_MENU = "plugin.manager.item.menu"

	const val EXTERNAL_FILE_INSTALL = "external.file.install"
	const val TEMPLATE_MANAGER = "template.manager"
	const val TEMPLATE_TABBED_ACTIVITY = "template.tabbed.activity"
	const val TEMPLATE_LEGACY_PROJECT = "template.legacy.project"
	const val TEMPLATE_EMPTY_ACTIVITY = "template.empty.activity"
	const val TEMPLATE_BOTTOM_NAV_ACTIVITY = "template.bottomnav.activity"
	const val TEMPLATE_COMPOSE_ACTIVITY = "template.compose.activity"
	const val TEMPLATE_BASIC_ACTIVITY = "template.basic.activity"
	const val TEMPLATE_NO_ACTIVITY = "template.no.activity"
	const val TEMPLATE_NAV_DRAWER_ACTIVITY = "template.navdrawer.activity"
	const val TEMPLATE_NDK_ACTIVITY = "template.ndk.activity"

	// Editor screen
	const val EDITOR_PROJECT_OVERVIEW = "project.overview"
	const val EDITOR_BUILD_STATUS = "project.status"

	// Code Actions menu
	const val EDITOR_CODE_ACTIONS_COMMENT = "editor.codeactions.comment"
	const val EDITOR_CODE_ACTIONS_UNCOMMENT = "editor.codeactions.uncomment"
	const val EDITOR_CODE_ACTIONS_GOTO_DEF = "editor.codeactions.gotodef"
	const val EDITOR_CODE_ACTIONS_FIND_REFS = "editor.codeactions.findrefs"
	const val EDITOR_CODE_ACTIONS_FIX_IMPORTS = "editor.codeactions.fiximports"
	const val EDITOR_CODE_ACTIONS_FIX_IMPORTS_DIALOG = "editor.codeactions.fiximports.dialog"
	const val EDITOR_CODE_ACTIONS_SETTER_GETTER = "editor.codeactions.settergetter"
	const val EDITOR_CODE_ACTIONS_SETTER_GETTER_DIALOG = "editor.codeactions.settergetter.dialog"
	const val EDITOR_CODE_ACTIONS_OVERRIDE_SUPER = "editor.codeactions.overridesuper"
	const val EDITOR_CODE_ACTIONS_OVERRIDE_SUPER_DIALOG = "editor.codeactions.overridesuper.dialog"
	const val EDITOR_CODE_ACTIONS_GEN_CONSTRUCTOR = "editor.codeactions.genconstructor"
	const val EDITOR_CODE_ACTIONS_GEN_CONSTRUCTOR_DIALOG =
		"editor.codeactions.genconstructor.dialog"
	const val EDITOR_CODE_ACTIONS_GEN_TO_STRING = "editor.codeactions.gentostring"
	const val EDITOR_CODE_ACTIONS_GEN_TO_STRING_DIALOG = "editor.codeactions.gentostring.dialog"
	const val EDITOR_CODE_ACTIONS_UNUSED_IMPORTS = "editor.codeactions.unusedimports"
	const val EDITOR_CODE_ACTIONS_ORGANIZE_IMPORTS = "editor.codeactions.organizeimports"
	const val EDITOR_CODE_ACTIONS_TRY_CATCH = "editor.codeactions.trycatch"
	const val EDITOR_CODE_ACTIONS_EXTRACT_VARIABLE = "editor.codeactions.extractvariable"
	const val EDITOR_CODE_ACTIONS_EXTRACT_METHOD = "editor.codeactions.extractmethod"

	// Kotlin code actions. Tags are per-language even where the action exists in both languages,
	// so the tooltip can describe the Kotlin behaviour (see ADFA-4730).
	const val EDITOR_CODE_ACTIONS_KT_COMMENT = "editor.codeactions.kotlin.comment"
	const val EDITOR_CODE_ACTIONS_KT_UNCOMMENT = "editor.codeactions.kotlin.uncomment"
	const val EDITOR_CODE_ACTIONS_KT_IMPORT_CLASS = "editor.codeactions.kotlin.importclass"
	const val EDITOR_CODE_ACTIONS_KT_IMPORT_CLASS_DIALOG =
		"editor.codeactions.kotlin.importclass.dialog"
	const val EDITOR_CODE_ACTIONS_KT_ORGANIZE_IMPORTS = "editor.codeactions.kotlin.organizeimports"
	const val EDITOR_CODE_ACTIONS_KT_IMPLEMENT_MEMBERS = "editor.codeactions.kotlin.implementmembers"
	const val EDITOR_CODE_ACTIONS_KT_NULL_SAFETY_FIX = "editor.codeactions.kotlin.nullsafetyfix"
	const val EDITOR_CODE_ACTIONS_KT_NULL_SAFETY_FIX_DIALOG =
		"editor.codeactions.kotlin.nullsafetyfix.dialog"
	const val EDITOR_CODE_ACTIONS_KT_SURROUND_TRY_CATCH = "editor.codeactions.kotlin.trycatch"
	const val EDITOR_CODE_ACTIONS_KT_GOTO_DEF = "editor.codeactions.kotlin.gotodef"
	const val EDITOR_CODE_ACTIONS_KT_FIND_REFS = "editor.codeactions.kotlin.findrefs"
	const val EDITOR_CODE_ACTIONS_KT_EXTRACT_VARIABLE = "editor.codeactions.kotlin.extractvariable"
	const val EDITOR_CODE_ACTIONS_KT_EXTRACT_METHOD = "editor.codeactions.kotlin.extractmethod"
	const val EDITOR_CODE_ACTIONS_KT_INLINE_VARIABLE = "editor.codeactions.kotlin.inlinevariable"

	const val EXIT_TO_MAIN = "exit.to.main"

	// Main Page
	const val MAIN_GET_STARTED = "main.get.started"
	const val PROJECT_OPEN = "project.open"
	const val MAIN_PROJECT_DELETE = "main.project.delete"
	const val MAIN_HELP = "main.help"
	const val FEEDBACK = "feedback"
	const val MAIN_PREFERENCES = "main.prefs"
	const val MAIN_TERMINAL = "main.terminal"
	const val MAIN_GIT = "main.git"

	// Editor toolbar
	const val EDITOR_TOOLBAR_NAV_ICON = "project.menu"
	const val EDITOR_TOOLBAR_QUICK_RUN = "project.run"
	const val EDITOR_TOOLBAR_DEBUG = "project.debug"
	const val EDITOR_TOOLBAR_PROFILE = "project.profiler"
	const val EDITOR_TOOLBAR_FIND = "project.find.top"
	const val EDITOR_TOOLBAR_FIND_IN_PROJECT = "project.find.in.project"
	const val EDITOR_TOOLBAR_FIND_IN_FILE = "editor.find.in.file"
	const val EDITOR_TOOLBAR_SYNC = "project.sync"
	const val EDITOR_TOOLBAR_LAUNCH_APP = "project.launch.app"
	const val EDITOR_TOOLBAR_EXPORT_APK = "project.export.apk"
	const val EDITOR_TOOLBAR_UNDO = "editor.undo"
	const val EDITOR_TOOLBAR_REDO = "editor.redo"
	const val EDITOR_TOOLBAR_QUICK_SAVE = "project.save"
	const val EDITOR_TOOLBAR_PREVIEW_LAYOUT = "editor.layout.preview"
	const val EDITOR_TOOLBAR_PREVIEW_COMPOSE = "editor.compose.preview"
	const val EDITOR_TOOLBAR_COMPUTER_VISION = "project.layout.vision"
	const val EDITOR_TOOLBAR_LOG_SENDER = "editor.disconnect.logsenders"
	const val EDITOR_TOOLBAR_QUICK_BUILD = "project.quickbuild"

	// Floating window chrome
	const val WINDOW_MINIMIZE = "window-min"
	const val WINDOW_MAXIMIZE = "window-max"
	const val WINDOW_DOCK = "window-dock"
	const val WINDOW_UNDOCK = "window-undock"

	/**
	 * The floating window's close control.
	 *
	 * Distinct from [WINDOW_UNDOCK], which names the opposite action and belongs to the editor
	 * controls that open something in a window. The chrome's close button borrowed that tag, so a
	 * long press on it answered "Opens the file in a separate window".
	 */
	const val WINDOW_CLOSE = "window-close"

	// Delete project
	const val DELETE_PROJECT = "project.delete"
	const val DELETE_PROJECT_SELECT = "project.delete.select"
	const val DELETE_PROJECT_BUTTON = "project.delete.button"
	const val DELETE_PROJECT_CONFIRM = "project.delete.confirm"
	const val DELETE_PROJECT_DIALOG = "project.delete.dialog"

	const val PROJECT_NEW = "project.new"
	const val PROJECT_RECENT_TOP = "project.recent.top"
	const val PROJECT_INFO_TOOLTIP = "project.recent.info"
	const val PROJECT_RECENT_RENAME = "project.recent.rename"
	const val PROJECT_RECENT_DUPLICATE = "project.recent.duplicate"
	const val PROJECT_OPEN_FOLDER = "project.open.folder"

	const val PROJECT_ITEM_COPYPATH = "project.item.copypath"
	const val PROJECT_ITEM_DELETE = "project.item.delete"
	const val PROJECT_CONFIRM_DELETE = "project.confirm.delete"
	const val PROJECT_FOLDER_NEWFILE = "project.folder.newfile"
	const val PROJECT_FOLDER_NEW_FOLDER = "project.folder.newfolder"
	const val PROJECT_NEWFILE_DIALOG = "project.newfile.dialog"
	const val PROJECT_FOLDER_NEWTYPE = "project.folder.newtype"
	const val PROJECT_FOLDER_NEWXML = "project.folder.newxml"
	const val PROJECT_ITEM_RENAME = "project.item.rename"
	const val PROJECT_RENAME_DIALOG = "project.rename.dialog"
	const val PROJECT_DUPLICATE_DIALOG = "project.duplicate.dialog"
	const val PROJECT_NEW_FOLDER_DIALOG = "project.newfolder.dialog"
	const val PROJECT_FOLDER_HELP = "project.folder.help"
	const val PROJECT_FILE_OPENWITH = "project.file.openwith"

	// Template Details
	const val SETUP_PREVIOUS = "setup.previous"
	const val SETUP_OVERVIEW = "setup.overview"
	const val SETUP_CREATE_PROJECT = "setup.create.project"
	const val PROJECT_NAME_PARAM = "setup.app.name"
	const val PACKAGE_NAME_PARAM = "setup.package.name"
	const val PROJECT_LANGUAGE_PARAM = "setup.project.language"
	const val MIN_SDK_PARAM = "setup.minimum.sdk"
	const val USE_KTS_PARAM = "setup.kotlin.script.language"
	const val INIT_GIT_REPO = "project.git.init"

	// Debugger
	const val PROJECT_DEBUGGER_OUTPUT = "project.debugger.output"
	const val DEBUG_THREAD_SELECTOR = "debug.thread.selector"
	const val DEBUG_OUTPUT_VARIABLES = "debug.output.variables"
	const val DEBUG_OUTPUT_CALLSTACK = "debug.output.callstack"
	const val DEBUG_NOT_CONNECTED = "debug.not.connected"
	const val DEBUG_THREAD_SELECT_DIALOG = "debug.thread.select.dialog"
	const val EDITOR_CHARACTER_TOOLBAR = "editor.character.toolbar"

	const val DIALOG_FIND_IN_PROJECT = "project.find.dialog"
	const val DIALOG_FIND_IN_FILE = "file.find.dialog"
	const val DIALOG_FIND_IN_FILE_OPTIONS = "file.find.options"
	const val DIALOG_REPLACE_IN_FILE = "file.find.replace.dialog"
	const val PROJECT_FILENAME = "project.filename"
	const val EDITOR_FILE_CLOSE_OPTIONS = "editor.file.close.options"
	const val PROJECT_FILE_HELP = "project.file.help"

	// Debugger Actions
	const val DEBUGGER_ACTION_MOVE = "debug.toolbar.move"
	const val DEBUGGER_ACTION_PAUSE_RESUME = "debug.toolbar.pauseresume"
	const val DEBUGGER_ACTION_STEP_OVER = "debug.toolbar.stepover"
	const val DEBUGGER_ACTION_STEP_INTO = "debug.toolbar.stepinto"
	const val DEBUGGER_ACTION_STEP_OUT = "debug.toolbar.stepout"
	const val DEBUGGER_ACTION_KILL = "debug.toolbar.kill"
	const val DEBUGGER_ACTION_RESTART = "debug.toolbar.restart"

	// "Before you debug" card
	const val DEBUG_APP_CARD = "debug.app.card"
	const val DEBUG_APP_DONT_ASK = "debug.app.dontask"
	const val DEBUG_APP_OPEN_SETTINGS = "debug.app.opensettings"
	const val DEBUG_APP_DEBUG_NOW = "debug.app.debugnow"
	const val DEBUG_APP_CANCEL = "debug.app.cancel"

	const val PROJECT_PLUGIN_TAB = "project.plugin.tab"

	// Git
	const val GIT_DOWNLOAD_SCREEN = "git.download"
	const val GIT_PREFS = "git.prefs"
	const val PROJECT_GIT = "project.git"
	const val PROJECT_GIT_SUMMARY = "project.git.summary"
	const val PROJECT_GIT_DESCRIPTION = "project.git.description"
	const val PROJECT_GIT_FILES = "project.git.files"
	const val PROJECT_GIT_ID = "project.git.id"
	const val PROJECT_GIT_COMMIT = "project.git.commit"
	const val PROJECT_GIT_COMMIT_HISTORY = "project.git.commit.history"
	const val PROJECT_GIT_ABORT = "project.git.abort"
	const val GIT_COMMIT_HISTORY = "git.commit.history"
	const val GIT_DIALOG_SAVE = "git.dialog.save"
	const val GIT_DIALOG_MERGE_CONFLICTS = "git.dialog.mergeconflicts"
	const val GIT_DIALOG_PULL_FAIL = "git.dialog.pullfail"
	const val GIT_DIALOG_PUSH_FAIL = "git.dialog.pushfail"
	const val GIT_DIALOG_ABORT_MERGE = "git.dialog.abortmerge"
	const val GIT_PUSH = "git.action.push"
	const val GIT_PULL = "git.action.pull"
	const val GIT_BRANCHES = "project.git.branchmgt"
	const val GIT_REFRESH = "git.action.refresh"

	// Editor metrics carousel (ADFA-5510). Unprefixed like every other tag here: the lookup is by
	// tag AND category, and the category column already carries "ide".
	const val CAROUSEL_PANEL = "carousel.panel"
	const val CAROUSEL_TITLE = "carousel.title"
	const val CAROUSEL_PREVIOUS = "carousel.previous"
	const val CAROUSEL_NEXT = "carousel.next"
	const val CAROUSEL_SNAPSHOT = "carousel.snapshot"
	const val CAROUSEL_EXPORT = "carousel.export"
	const val CAROUSEL_CHART_MEMORY = "carousel.chart.memory"
	const val CAROUSEL_CHART_NETWORK = "carousel.chart.network"
	const val CAROUSEL_CHART_POWER = "carousel.chart.power"
	const val CAROUSEL_BATTERY = "carousel.battery"
	const val CAROUSEL_AXIS_TIME = "carousel.axis.time"
	const val CAROUSEL_RATE = "carousel.rate"
	const val CAROUSEL_UNDOCKED = "carousel.undocked"
}

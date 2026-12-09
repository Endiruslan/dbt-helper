package com.dbthelper.core

import com.dbthelper.settings.DbtHelperSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.yaml.snakeyaml.Yaml

/**
 * Project service (single shared instance) so the discovered dbt roots are cached once and
 * reused everywhere instead of every caller re-running a project-wide index query.
 */
@Service(Service.Level.PROJECT)
class DbtProjectLocator(private val project: Project) {

    // null = not computed yet; empty list = computed, no dbt project found.
    @Volatile
    private var cachedDbtRoots: List<VirtualFile>? = null
    private val warming = AtomicBoolean(false)

    fun findAllDbtRoots(): List<VirtualFile> {
        cachedDbtRoots?.let { return it }

        // FilenameIndex is an index query and is prohibited on the EDT (2026.2 turns this into
        // a "Slow operations are prohibited on EDT" error). Warm the cache on a background thread
        // and return empty for now; UI refreshes when the manifest (re)loads, and the background
        // startup parse warms this before the user interacts anyway.
        if (ApplicationManager.getApplication().isDispatchThread) {
            scheduleWarm()
            return emptyList()
        }

        return computeRoots().also { cachedDbtRoots = it }
    }

    // Must only be called off the EDT (executeSynchronously() forbids the EDT); callers guarantee this.
    private fun computeRoots(): List<VirtualFile> =
        ReadAction.nonBlocking<List<VirtualFile>> {
            val scope = GlobalSearchScope.projectScope(project)
            FilenameIndex.getVirtualFilesByName("dbt_project.yml", scope)
                .mapNotNull { it.parent }
                .sortedBy { it.path.length }
        }.inSmartMode(project).executeSynchronously()

    private fun scheduleWarm() {
        if (!warming.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                cachedDbtRoots = computeRoots()
            } finally {
                warming.set(false)
            }
        }
    }

    fun findProjectRoot(file: VirtualFile? = null): VirtualFile? {
        overrideRoot()?.let { return it }
        if (file != null) nearestRootAbove(file)?.let { return it }

        // Fallback: return the first (shortest path) discovered dbt root
        val roots = findAllDbtRoots()
        return roots.firstOrNull()
    }

    /**
     * The dbt project [file] belongs to, or null if it is outside every dbt project. Unlike
     * [findProjectRoot] it never falls back to another root and never queries an index, so it is
     * cheap and EDT-safe (called by the language substitutor for every `.sql` file).
     */
    fun findEnclosingProjectRoot(file: VirtualFile): VirtualFile? {
        overrideRoot()?.let { if (VfsUtilCore.isAncestor(it, file, true)) return it }
        return nearestRootAbove(file)
    }

    /**
     * Directories under [root] whose `.sql` files are dbt templates: model, macro, test, analysis and
     * snapshot paths from dbt_project.yml (dbt's defaults when unset) plus installed packages. Other
     * `.sql` in the repo are plain SQL and must stay runnable (#21). Cached per dbt_project.yml stamp.
     */
    fun templateSqlDirs(root: VirtualFile): List<VirtualFile> {
        val projectFile = root.findChild("dbt_project.yml") ?: return emptyList()
        val stamp = projectFile.modificationStamp
        val paths = projectFile.getUserData(SQL_PATHS_KEY)?.takeIf { it.first == stamp }?.second
            ?: readTemplateSqlPaths(projectFile).also { projectFile.putUserData(SQL_PATHS_KEY, stamp to it) }
        return paths.mapNotNull { root.findFileByRelativePath(it) }
    }

    private fun readTemplateSqlPaths(projectFile: VirtualFile): List<String> {
        val data = try {
            projectFile.inputStream.use { Yaml().load<Map<String, Any?>>(it) }
        } catch (e: Exception) {
            null // unreadable yml: fall back to dbt's defaults
        } ?: emptyMap()
        return TEMPLATE_SQL_PATH_DEFAULTS.flatMap { (key, default) ->
            when (val value = data[key]) {
                is List<*> -> value.filterIsInstance<String>()
                is String -> listOf(value)
                else -> default
            }
        }
    }

    private fun overrideRoot(): VirtualFile? {
        val override = DbtHelperSettings.getInstance(project).state.dbtProjectRootOverride
        if (override.isBlank()) return null
        val overrideDir = LocalFileSystem.getInstance().findFileByPath(override) ?: return null
        return overrideDir.takeIf { it.findChild("dbt_project.yml") != null }
    }

    // Walk up from file to find nearest dbt_project.yml (VFS only, EDT-safe)
    private fun nearestRootAbove(file: VirtualFile): VirtualFile? {
        var dir: VirtualFile? = file.parent
        while (dir != null) {
            if (dir.findChild("dbt_project.yml") != null) return dir
            dir = dir.parent
        }
        return null
    }

    /** Directory under a project root holding dbt's artifacts, "target" unless overridden. */
    val targetDirName: String
        get() = DbtHelperSettings.getInstance(project).state.targetDirName.trim()
            .ifEmpty { DEFAULT_TARGET_DIR }

    fun getTargetDir(file: VirtualFile? = null): VirtualFile? {
        val root = findProjectRoot(file) ?: return null
        return targetDirOf(root)
    }

    /** dbt accepts a nested or absolute target-path, so this is not a plain findChild. */
    fun targetDirPath(root: VirtualFile): String =
        targetDirName.let { if (File(it).isAbsolute) it else "${root.path}/$it" }

    fun targetDirOf(root: VirtualFile): VirtualFile? =
        if (File(targetDirName).isAbsolute) LocalFileSystem.getInstance().findFileByPath(targetDirName)
        else root.findFileByRelativePath(targetDirName)

    fun getManifestFile(file: VirtualFile? = null): VirtualFile? {
        return getTargetDir(file)?.findChild("manifest.json")
    }

    fun getCatalogFile(file: VirtualFile? = null): VirtualFile? {
        return getTargetDir(file)?.findChild("catalog.json")
    }

    fun getProfilesFile(): File? {
        // The IDE process does not inherit a shell's $DBT_PROFILES_DIR, so the setting comes first.
        val override = DbtHelperSettings.getInstance(project).state.profilesDirOverride.trim()
        if (override.isNotEmpty()) {
            val file = File(override, "profiles.yml")
            if (file.exists()) return file
        }

        val envDir = System.getenv("DBT_PROFILES_DIR")
        if (envDir != null) {
            val file = File(envDir, "profiles.yml")
            if (file.exists()) return file
        }

        // dbt >= 1.3 checks the project directory before ~/.dbt
        findProjectRoot()?.findChild("profiles.yml")?.let { return File(it.path) }

        val homeDir = System.getProperty("user.home")
        val file = File(homeDir, ".dbt/profiles.yml")
        return if (file.exists()) file else null
    }

    fun isInsideDbtProject(file: VirtualFile): Boolean {
        return findProjectRoot(file) != null
    }

    fun getRelativePath(file: VirtualFile): String? {
        val root = findProjectRoot(file) ?: return null
        val rootPath = root.path
        val filePath = file.path
        if (!filePath.startsWith(rootPath)) return null
        return filePath.removePrefix(rootPath).removePrefix("/")
    }

    fun hasDbtProjects(): Boolean {
        return findAllDbtRoots().isNotEmpty()
    }

    fun invalidateCache() {
        cachedDbtRoots = null
        project.service<CatalogParser>().invalidateCache()
    }

    companion object {
        /** dbt's own default; overridable in settings for projects that build artifacts elsewhere. */
        private const val DEFAULT_TARGET_DIR = "target"

        private val SQL_PATHS_KEY = Key.create<Pair<Long, List<String>>>("dbtHelper.templateSqlPaths")

        /** https://docs.getdbt.com/reference/dbt_project.yml */
        private val TEMPLATE_SQL_PATH_DEFAULTS = mapOf(
            "model-paths" to listOf("models"),
            "macro-paths" to listOf("macros"),
            "test-paths" to listOf("tests"),
            "analysis-paths" to listOf("analyses"),
            "snapshot-paths" to listOf("snapshots"),
            "packages-install-path" to listOf("dbt_packages"),
        )

        fun getInstance(project: Project): DbtProjectLocator = project.service()
    }
}

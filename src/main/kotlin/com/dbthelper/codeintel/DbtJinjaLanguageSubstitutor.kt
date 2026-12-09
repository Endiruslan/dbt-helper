package com.dbthelper.codeintel

import com.dbthelper.core.DbtProjectLocator
import com.intellij.lang.Language
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.LanguageSubstitutor
import com.intellij.psi.templateLanguages.DefaultOuterLanguagePatcher
import com.intellij.psi.templateLanguages.TemplateDataElementType

/**
 * Opens `.sql` files in a dbt project's own folders (models, macros, tests, analyses, snapshots,
 * packages; see [DbtProjectLocator.templateSqlDirs]) as Jinja2 templates with SQL as the template data language,
 * so `{{ ... }}` / `{% ... %}` are parsed as Jinja instead of breaking the SQL parser
 * ("<join> expected, got '{'"). The bundled JetBrains dbt plugin did this until it was unbundled
 * in 2026.3. Jinja2 ships with the Python plugin (PyCharm, IDEA Ultimate + Python, DataSpell);
 * without it the language is not registered and files stay plain SQL.
 *
 * The data language falls out of Jinja2's own logic: for `model.sql` it takes the `.sql` file
 * type's language and runs the SQL substitutors (our Jinja2 result is skipped there), so the
 * project's SQL dialect mapping still applies.
 */
class DbtJinjaLanguageSubstitutor : LanguageSubstitutor() {
    override fun getLanguage(file: VirtualFile, project: Project): Language? {
        if (!file.extension.equals("sql", ignoreCase = true)) return null
        val jinja = Language.findLanguageByID(JINJA2_LANGUAGE_ID) ?: return null
        if (project.isDisposed) return null
        val locator = DbtProjectLocator.getInstance(project)
        val root = locator.findEnclosingProjectRoot(file) ?: return null
        // Only dbt's own folders. Scripts elsewhere in the repo (and compiled SQL in target/) are
        // plain SQL, and a Jinja2 file can't be executed on a data source (#21).
        if (locator.templateSqlDirs(root).none { VfsUtilCore.isAncestor(it, file, false) }) return null
        return jinja
    }

    companion object {
        const val JINJA2_LANGUAGE_ID = "Jinja2"
    }
}

/**
 * When a Jinja block is cut out of the SQL, put an identifier placeholder in its place, so
 * `FROM {{ ref('orders') }}` reaches the SQL parser as `FROM <identifier>` rather than `FROM`.
 */
class DbtJinjaOuterLanguagePatcher : TemplateDataElementType.OuterLanguageRangePatcher {
    override fun getTextForOuterLanguageInsertionRange(
        templateDataElementType: TemplateDataElementType,
        outerElementText: CharSequence
    ): String? {
        // Jinja2's template data element type belongs to the DjangoTemplate language.
        if (templateDataElementType.language.id != DJANGO_TEMPLATE_LANGUAGE_ID) return null
        return DefaultOuterLanguagePatcher.OUTER_EXPRESSION_PLACEHOLDER
    }

    private companion object {
        const val DJANGO_TEMPLATE_LANGUAGE_ID = "DjangoTemplate"
    }
}

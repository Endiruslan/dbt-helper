package com.dbthelper.codeintel

import com.intellij.lang.Language
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Needs an IDE with Jinja2 (Python plugin) and SQL (Database Tools), e.g.
 * `./gradlew test -PplatformLocalPath=/Applications/PyCharm.app`. On the default IU build the
 * Jinja2 language is absent and these tests return early.
 */
class DbtJinjaLanguageSubstitutorTest : BasePlatformTestCase() {

    private val model = """
        {{ config(materialized='incremental', unique_key='id') }}

        with src as (
            select * from {{ source('jaffle', 'raw_orders') }}
        ),
        joined as (
            select s.id, c.name
            from src s
            left join {{ ref('stg_customers') }} c on c.id = s.customer_id
        )
        select * from joined
        {% if is_incremental() %}
        where id > (select max(id) from {{ this }})
        {% endif %}
    """.trimIndent()

    private fun jinjaAvailable(): Boolean = Language.findLanguageByID("Jinja2") != null &&
        Language.findLanguageByID("SQL") != null

    /** Parser errors in every PSI tree of the file (Jinja and SQL); the editor shows these in red. */
    private fun parseErrors(): List<String> {
        val viewProvider = myFixture.file.viewProvider
        return viewProvider.languages.flatMap { lang ->
            PsiTreeUtil.findChildrenOfType(viewProvider.getPsi(lang), PsiErrorElement::class.java)
                .map { "${lang.id}: ${it.errorDescription} at ${it.textOffset}" }
        }
    }

    fun testDbtModelIsJinjaOverSqlWithoutParseErrors() {
        if (!jinjaAvailable()) return
        myFixture.addFileToProject("shop/dbt_project.yml", "name: shop\n")
        val file = myFixture.addFileToProject("shop/models/orders.sql", model)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)

        val viewProvider = myFixture.file.viewProvider
        assertEquals("Jinja2", viewProvider.baseLanguage.id)
        assertTrue(
            "SQL should be the template data language, got ${viewProvider.languages}",
            viewProvider.languages.any { it.isKindOf(Language.findLanguageByID("SQL")!!) }
        )
        assertEmpty(parseErrors())
    }

    /** Guards the test above: the same text in a plain .sql file does break the SQL parser. */
    fun testSqlOutsideDbtProjectStaysSqlAndHasTheReportedErrors() {
        if (!jinjaAvailable()) return
        val file = myFixture.addFileToProject("scratch/orders.sql", model)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)

        assertTrue(myFixture.file.language.isKindOf(Language.findLanguageByID("SQL")!!))
        // The errors from the bug report: "OJ expected, got '{'", "OJ expected, got 'source'".
        assertTrue(parseErrors().toString(), parseErrors().any { "got '{'" in it })
    }

    fun testCompiledSqlInTargetStaysSql() {
        if (!jinjaAvailable()) return
        myFixture.addFileToProject("shop/dbt_project.yml", "name: shop\n")
        val file = myFixture.addFileToProject("shop/target/compiled/shop/models/orders.sql", "select 1")
        myFixture.configureFromExistingVirtualFile(file.virtualFile)

        assertTrue(myFixture.file.language.isKindOf(Language.findLanguageByID("SQL")!!))
    }

    fun testCompletesDbtFunctionNamesAfterBraces() {
        if (!jinjaAvailable()) return
        myFixture.addFileToProject("shop/dbt_project.yml", "name: shop\n")
        val file = myFixture.addFileToProject("shop/models/m.sql", "select * from {{ sou }}")
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        myFixture.editor.caretModel.moveToOffset(file.text.indexOf("sou") + 3)

        val items = myFixture.completeBasic()
        // A single match is inserted right away and completeBasic() returns null.
        if (items == null) {
            myFixture.checkResult("select * from {{ source(<caret>) }}")
        } else {
            assertContainsElements(items.map { it.lookupString }, "source")
        }
    }

    fun testUnresolvedRefWarningsAreCollectedFromOneRootOnly() {
        if (!jinjaAvailable()) return
        myFixture.addFileToProject("shop/dbt_project.yml", "name: shop\n")
        val file = myFixture.addFileToProject("shop/models/orders.sql", model)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)

        val viewProvider = myFixture.file.viewProvider
        assertTrue(viewProvider.languages.size > 1)
        val annotator = DbtExternalAnnotator()
        val collected = viewProvider.languages.mapNotNull { viewProvider.getPsi(it)?.let(annotator::collectInformation) }
        assertEquals(1, collected.size)
    }

    /** #21: plain SQL elsewhere in a dbt repo must stay SQL so it can be run on a data source. */
    fun testSqlOutsideDbtFoldersStaysSql() {
        if (!jinjaAvailable()) return
        myFixture.addFileToProject("shop/dbt_project.yml", "name: shop\n")
        val file = myFixture.addFileToProject("shop/scripts/adhoc.sql", "select 1")
        myFixture.configureFromExistingVirtualFile(file.virtualFile)

        assertTrue(myFixture.file.language.isKindOf(Language.findLanguageByID("SQL")!!))
    }

    fun testModelPathsComeFromDbtProjectYml() {
        if (!jinjaAvailable()) return
        myFixture.addFileToProject("shop/dbt_project.yml", "name: shop\nmodel-paths: [\"src/models\"]\n")
        val custom = myFixture.addFileToProject("shop/src/models/a.sql", model)
        val default = myFixture.addFileToProject("shop/models/b.sql", "select 1")

        myFixture.configureFromExistingVirtualFile(custom.virtualFile)
        assertEquals("Jinja2", myFixture.file.viewProvider.baseLanguage.id)
        myFixture.configureFromExistingVirtualFile(default.virtualFile)
        assertTrue(myFixture.file.language.isKindOf(Language.findLanguageByID("SQL")!!))
    }
}

package tv.own.owntv.core.customize

import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.database.entity.CategoryEntity

/** One provider folder in a custom category's "Linked folders" list. [key] is its customization key. */
data class FolderChoice(val key: String, val name: String, val sourceId: Long, val linked: Boolean)

/**
 * The provider folders custom category [customId] can follow, in the order of [categories] (playlist by
 * playlist), under the names the user gave them. Hidden folders are offered too: hiding the original and
 * following it from a category of one's own is the point. Adult folders are not on a [kids] profile.
 */
fun SectionCustomizations.folderChoices(customId: String, categories: List<CategoryEntity>, kids: Boolean): List<FolderChoice> {
    val linked = customCategories.firstOrNull { it.id == customId }?.folders.orEmpty()
    return categories.filterNot { kids && AdultCategoryClassifier.isAdult(it.name) }.map {
        val key = CustomizeKeys.category(it)
        FolderChoice(key, categoryNames[key] ?: it.name, it.sourceId, key in linked)
    }
}

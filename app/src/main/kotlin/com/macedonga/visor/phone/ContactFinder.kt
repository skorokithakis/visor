package com.macedonga.visor.phone

import android.Manifest
import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.DisplayNameSources
import com.macedonga.visor.ui.allows
import dagger.hilt.android.qualifiers.ApplicationContext
import java.text.Normalizer
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** "other", for a number whose kind the phone does not give a name to, including a label the wearer wrote. */
private const val OTHER = "other"

/**
 * One of a contact's numbers. [kind] is mobile, home, work, the contact's own label, or [OTHER]; [custom] when it is the
 * wearer's own label.
 */
data class ContactNumber(
    val contact: Long, val name: String, val number: String, val kind: String, val primary: Boolean, val custom: Boolean = false,
) {
    /**
     * "Anna Rossi, mobile": the name and the kind, the only form of a number the model is told. A label the wearer wrote
     * reads as [OTHER], as it may hold digits of their own and is theirs, not a kind the model should say back.
     */
    val label: String get() = if (kind.isEmpty()) name else "$name, ${if (custom) OTHER else kind}"
}

/** The one contact number a name names, or the words for the model when there is none or several. */
sealed interface Pick {
    data class One(val number: ContactNumber) : Pick

    /** Nothing to dial or text: [ask] when the wearer has to choose or say the name again. */
    data class Not(val text: String, val ask: Boolean) : Pick
}

/**
 * The number the wearer means by a contact's name, as they say it to the glasses, for calling and texting alike. Nothing
 * it answers with holds a number: only a contact's name and the kind of number, or the names to choose between.
 */
@Singleton
class ContactFinder @Inject constructor(@ApplicationContext private val context: Context) {

    /** The number [who] names among [kind] numbers, or why there is none, or the names to choose between. */
    suspend fun pick(who: String, kind: String): Pick = withContext(Dispatchers.IO) {
        if (!context.allows(Manifest.permission.READ_CONTACTS)) return@withContext Pick.Not(NO_CONTACTS, false)
        val people = people()
        val query = plain(who)
        // A name of only accent marks leaves nothing to compare, and an empty prefix would match every contact.
        if (query.isEmpty()) return@withContext Pick.Not(TOO_SHORT, true)
        // Under four letters nearly every name starts so; a name saved exactly so is the wearer being clear.
        if (query.length < SHORTEST_QUERY && people.none { plain(it.name) == query }) return@withContext Pick.Not(TOO_SHORT, true)
        val nicknamed = nicknames(query)
        val matched = people.filter {
            it.contact in nicknamed || plain(it.name).startsWith(query) || words(it.name).any { word -> word.startsWith(query) }
        }
        if (matched.isEmpty()) return@withContext Pick.Not(NONE, true)
        // The contact saved exactly as the wearer said it beats everyone whose name only starts so.
        val exact = matched.filter { plain(it.name) == query }
        val left = exact.ifEmpty { matched }
        if (left.size > 1) return@withContext Pick.Not(several(left), true)
        Pick.One(choose(left.single().numbers, kind))
    }

    /** Every contact with a number, by the phone's own order: its favourites first, then by name. */
    private fun people(): List<ContactPerson> {
        val rows = context.contentResolver.query(
            Phone.CONTENT_URI,
            arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.DISPLAY_NAME_SOURCE, Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.IS_SUPER_PRIMARY),
            null, null, "${Phone.STARRED} DESC, ${Phone.DISPLAY_NAME} ASC",
        )?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    // A display name the phone took from a number or an address is not a name, and would put either in
                    // the model's answer.
                    val source = cursor.getInt(2)
                    if (source == DisplayNameSources.PHONE || source == DisplayNameSources.EMAIL) continue
                    val number = cursor.getString(3)?.takeIf { it.isNotBlank() } ?: continue
                    val type = cursor.getInt(4)
                    val kind = kindOf(type, cursor.getString(5))
                    add(
                        ContactNumber(
                            cursor.getLong(0), cursor.getString(1).orEmpty(), number, kind, cursor.getInt(6) != 0,
                            custom = type == Phone.TYPE_CUSTOM && kind != OTHER,
                        ),
                    )
                }
            }
        }.orEmpty()
        return rows.groupBy { it.contact }.map { (contact, numbers) -> ContactPerson(contact, numbers.first().name, numbers) }
    }

    /** The contacts whose nickname is exactly [query] once made plain, as the wearer may know them by it. */
    private fun nicknames(query: String): Set<Long> = context.contentResolver.query(
        Data.CONTENT_URI, arrayOf(Data.CONTACT_ID, Nickname.NAME), "${Data.MIMETYPE} = ?", arrayOf(Nickname.CONTENT_ITEM_TYPE), null,
    )?.use { cursor ->
        buildSet { while (cursor.moveToNext()) if (plain(cursor.getString(1).orEmpty()) == query) add(cursor.getLong(0)) }
    }.orEmpty()

    /** The number of [kind] asked for, else the contact's primary, else a mobile, else the first. */
    private fun choose(numbers: List<ContactNumber>, kind: String): ContactNumber {
        val ofKind = numbers.filter { it.kind.equals(kind, ignoreCase = true) }
        return ofKind.firstOrNull { it.primary } ?: ofKind.firstOrNull()
            ?: numbers.firstOrNull { it.primary }
            ?: numbers.firstOrNull { it.kind == MOBILE }
            ?: numbers.first()
    }

    /** What the model is told about [people] that all answer to the name: a duplicate, or names to choose between. */
    private fun several(people: List<ContactPerson>): String {
        val names = people.map { it.name }
        // "José García" and "Jose Garcia" are one name to the wearer, even when Contacts keeps both spellings.
        if (names.distinctBy { plain(it) }.size == 1) return "${people.size} contacts share the name ${names.first()}; rename one in Contacts."
        val more = people.size - MAX_LISTED
        return "Several contacts match: " + names.take(MAX_LISTED).joinToString("; ") +
            if (more > 0) "; and $more more, ask for a more specific name." else ". Ask the wearer which one."
    }

    private class ContactPerson(val contact: Long, val name: String, val numbers: List<ContactNumber>)

    private companion object {
        const val MOBILE = "mobile"
        const val SHORTEST_QUERY = 4
        const val MAX_LISTED = 10

        // None of these quotes what was asked for: the wearer's words may be a number, which the model never gets back.
        const val NO_CONTACTS = "Visor may not read the phone's contacts. Tell the wearer to allow Contacts in Visor, Settings > Phone access, " +
            "or to say the number."
        const val TOO_SHORT = "That name is too short to find a contact. Ask the wearer for the name as it is saved on the phone."
        const val NONE = "No contact matches that name. Ask the wearer for the name as it is saved on the phone, or for the number."

        val MARKS: Regex = Regex("\\p{M}+")
        // \p{L} and \p{Nd} are Unicode classes, where \w is ASCII only and would split a Greek or Cyrillic name apart.
        val WORD_BREAK: Regex = Regex("[^\\p{L}\\p{Nd}]+")

        fun kindOf(type: Int, label: String?): String = when (type) {
            Phone.TYPE_MOBILE -> MOBILE
            Phone.TYPE_HOME -> "home"
            Phone.TYPE_WORK, Phone.TYPE_WORK_MOBILE -> "work"
            Phone.TYPE_CUSTOM -> label?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: OTHER
            else -> OTHER
        }

        fun words(name: String): List<String> = plain(name).split(WORD_BREAK).filter { it.isNotEmpty() }

        /** [s] without accents or case, so that "José" and "JOSE" compare the same. */
        fun plain(s: String): String = Normalizer.normalize(s.trim(), Normalizer.Form.NFD).replace(MARKS, "").lowercase()
            // Java lowercases a word-final Σ to ς, so a shouted "ΜΑΡΙΣ" would miss a contact saved as "Μαρίσσα".
            .replace('ς', 'σ')
    }
}

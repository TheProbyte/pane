package tv.latentdiffusion.launcher

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract

/** The people in your phone's contacts, for search. Looked up on the phone, off the main thread. */
object People {

    /** [number]: the one they're set to be called on, or their first; [words]: what "text sam running late" says to them. */
    class Person(val id: Long, val lookup: String, val name: String, val number: String?, val words: String = "")

    fun find(ctx: Context, query: String, max: Int, words: String = ""): List<Person> {
        val out = ArrayList<Person>()
        if (query.isBlank()) return out
        try {
            val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(query))
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY,
                ContactsContract.Contacts.DISPLAY_NAME_PRIMARY, ContactsContract.Contacts.HAS_PHONE_NUMBER), null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < max) {
                    val name = c.getString(2) ?: continue
                    val id = c.getLong(0)
                    out.add(Person(id, c.getString(1) ?: "", name, if (c.getInt(3) != 0) numberOf(ctx, id) else null, words))
                }
            }
        } catch (e: Exception) { }
        return out
    }

    /** Who "sam running late" is for: the longest start of it that's someone's name, the rest being what to say. */
    fun reach(ctx: Context, said: String, max: Int): List<Person> {
        val parts = said.split(Regex("\\s+"))
        for (n in minOf(parts.size, 4) downTo 1) {
            val who = find(ctx, parts.take(n).joinToString(" "), max, parts.drop(n).joinToString(" ").replaceFirstChar { it.uppercase() })
            if (who.any { it.number != null }) return who.sortedBy { it.number == null }
        }
        return emptyList()
    }

    private fun numberOf(ctx: Context, id: Long): String? = try {
        ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?", arrayOf(id.toString()),
            "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC, ${ContactsContract.CommonDataKinds.Phone.IS_PRIMARY} DESC")
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) { null }
}

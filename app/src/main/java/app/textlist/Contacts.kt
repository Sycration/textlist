package app.textlist

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.icu.text.AlphabeticIndex
import android.icu.text.Collator
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.util.Locale

data class Number(val key: String, val raw: String)

data class Contact(
    val id: Long,
    val name: String,
    val photo: String?,
    val numbers: List<Number>,
)

/** One row of the main list: a contact, a group, or a number without a contact. */
data class Entry(
    val section: String,
    val name: String,
    val photo: String?,
    /** All threads that belong to this row. */
    val threads: List<String>,
    val unread: Int,
    val preview: Message?,
)

/** Reduces the different spellings of a phone number to a single key. */
class Addresses(context: Context) {
    private val country = context.getSystemService(TelephonyManager::class.java).run {
        simCountryIso.ifEmpty { networkCountryIso }.ifEmpty { Locale.getDefault().country }.uppercase()
    }

    fun key(raw: String): String {
        val s = raw.trim()
        if ("@" in s) return s.lowercase()
        if (s.any { it.isLetter() }) return s.uppercase() // alphanumeric sender
        return PhoneNumberUtils.formatNumberToE164(s, country)
            ?: PhoneNumberUtils.normalizeNumber(s).ifEmpty { s }
    }

    fun display(key: String): String = PhoneNumberUtils.formatNumber(key, country) ?: key
}

class Directory(val contacts: List<Contact>, private val addresses: Addresses) {
    private val byKey = buildMap { contacts.forEach { c -> c.numbers.forEach { putIfAbsent(it.key, c) } } }

    fun contact(key: String): Contact? = byKey[key]
    fun name(key: String): String = byKey[key]?.name ?: addresses.display(key)
    fun title(thread: String): String = thread.split(";").joinToString { name(it) }
    fun threadsOf(thread: String): List<String> = byKey[thread]?.numbers?.map { it.key } ?: listOf(thread)

    fun entries(messages: List<Message>): List<Entry> {
        val active = messages.filter { !it.filed && (it.unread || it.failed) }.groupBy { it.thread }
        fun entry(name: String, photo: String?, threads: List<String>): Entry {
            val own = threads.flatMap { active[it].orEmpty() }
            return Entry(section(name), name, photo, threads, own.size, own.maxByOrNull { it.time })
        }
        val known = contacts.map { c -> entry(c.name, c.photo, c.numbers.map { it.key }) }
        val others = active.keys.filter { it !in byKey }.map { entry(title(it), null, listOf(it)) }
        val collator = Collator.getInstance()
        return (known + others).sortedWith(
            compareBy<Entry> { it.section == "#" }
                .thenBy { bucket(it.name) }
                .thenComparator { a, b -> collator.compare(a.name, b.name) }
        )
    }

    companion object {
        private val index by lazy {
            AlphabeticIndex<Unit>(Locale.getDefault()).addLabels(Locale.ENGLISH).buildImmutableIndex()
        }

        private fun bucket(name: String) = index.getBucketIndex(name)

        private fun section(name: String): String {
            val b = index.getBucket(bucket(name))
            return if (b.labelType == AlphabeticIndex.Bucket.LabelType.NORMAL && name.first().isLetter()) b.label else "#"
        }

        fun load(context: Context, addresses: Addresses): Directory {
            if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
                return Directory(emptyList(), addresses)
            val found = LinkedHashMap<Long, Contact>()
            context.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.PHOTO_URI, Phone.NUMBER, Phone.NORMALIZED_NUMBER),
                null, null, "${Phone.IS_SUPER_PRIMARY} DESC, ${Phone.IS_PRIMARY} DESC, (${Phone.TYPE}=${Phone.TYPE_MOBILE}) DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val raw = c.getString(3)?.takeIf { it.isNotBlank() } ?: continue
                    val number = Number(c.getString(4) ?: addresses.key(raw), raw)
                    val id = c.getLong(0)
                    val old = found[id] ?: Contact(id, c.getString(1)?.trim()?.ifEmpty { null } ?: raw, c.getString(2), emptyList())
                    if (old.numbers.none { it.key == number.key }) found[id] = old.copy(numbers = old.numbers + number)
                }
            }
            return Directory(found.values.toList(), addresses)
        }
    }
}

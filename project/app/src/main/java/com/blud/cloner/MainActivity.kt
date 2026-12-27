package com.blud.cloner

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private class Item(val name: String, val info: ApplicationInfo) {
        override fun toString() = "$name\n${info.packageName}"
    }

    private lateinit var status: TextView
    private lateinit var list: ListView
    private val apps = ArrayList<Item>()
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        status = TextView(this).apply { text = "Tap an app to clone it, or pick an APK file." }
        val pick = Button(this).apply {
            text = "Pick APK file"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/vnd.android.package-archive")
                startActivityForResult(intent, PICK)
            }
        }
        val search = EditText(this).apply { hint = "Search apps"; setSingleLine() }
        list = ListView(this)

        root.addView(status)
        root.addView(pick)
        root.addView(search)
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        list.setOnItemClickListener { parent, _, position, _ ->
            val item = parent.getItemAtPosition(position) as Item
            val files = listOf(item.info.sourceDir) +
                (item.info.splitSourceDirs?.toList() ?: emptyList())
            ask(item.name, item.info.packageName, files.map { File(it) })
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = show(s.toString())
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        loadApps()
    }

    private fun loadApps() = thread {
        val launchable = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = packageManager.queryIntentActivities(launchable, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != packageName }
            .map { Item(it.loadLabel(packageManager).toString(), it) }
            .sortedBy { it.name.lowercase() }
        runOnUiThread {
            apps.clear()
            apps.addAll(found)
            show("")
        }
    }

    private fun show(query: String) {
        val shown = apps.filter { it.toString().contains(query, ignoreCase = true) }
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, shown)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != PICK || resultCode != RESULT_OK || uri == null) return
        status.text = "Reading file…"
        thread {
            try {
                val file = File(cacheDir, "picked.apk")
                contentResolver.openInputStream(uri)!!.use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                val info = packageManager.getPackageArchiveInfo(file.path, 0)
                    ?: error("That file isn't a valid APK")
                val app = info.applicationInfo!!
                app.sourceDir = file.path
                app.publicSourceDir = file.path
                val name = app.loadLabel(packageManager).toString()
                runOnUiThread { ask(name, info.packageName, listOf(file)) }
            } catch (e: Exception) {
                report("Failed: ${e.message}")
            }
        }
    }

    private fun ask(name: String, oldPackage: String, files: List<File>) {
        if (busy) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        var number = 2
        while (installed("$oldPackage.clone$number")) number++
        val label = EditText(this).apply { setText("$name $number") }
        val pkg = EditText(this).apply { setText("$oldPackage.clone$number") }
        box.addView(TextView(this).apply { text = "Name on home screen" })
        box.addView(label)
        box.addView(TextView(this).apply { text = "New package name" })
        box.addView(pkg)

        AlertDialog.Builder(this)
            .setTitle("Clone $name")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clone") { _, _ ->
                start(files, pkg.text.toString().trim(), label.text.toString().trim())
            }
            .show()
    }

    private fun installed(pkg: String) =
        runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun start(files: List<File>, newPackage: String, label: String) {
        if (!newPackage.matches(Regex("""[A-Za-z]\w*(\.[A-Za-z]\w*)+"""))) {
            status.text = "Bad package name. Use something like com.example.app.clone2"
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            status.text = "Allow installs for this app, then try again."
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                )
            )
            return
        }
        busy = true
        thread {
            try {
                val output = Cloner.clone(
                    this, files, newPackage, label.ifEmpty { null }, ::report,
                )
                report("Installing…")
                install(output)
                report("Confirm the install when Android asks.")
            } catch (e: Exception) {
                report("Failed: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    /** All parts go in one session, which is how split APKs have to be installed. */
    private fun install(files: List<File>) {
        val installer = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL,
        )
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            files.forEachIndexed { i, file ->
                session.openWrite("part$i.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val result = PendingIntent.getBroadcast(
                this, id, Intent(this, InstallReceiver::class.java), flags,
            )
            session.commit(result.intentSender)
        }
    }

    private fun report(message: String) = runOnUiThread { status.text = message }

    private companion object {
        const val PICK = 1
    }
}

package com.Tomato

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TomatoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TomatoProvider(context.applicationContext))

        openSettings = { ctx ->
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val current = prefs.getString(KEY_TOKEN, "") ?: ""

            val input = EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                hint = "Cole o Bearer token aqui"
                setText(current)
            }

            AlertDialog.Builder(ctx)
                .setTitle("Tomato Token")
                .setView(input)
                .setPositiveButton("Salvar") { _, _ ->
                    val token = input.text.toString().trim()
                    prefs.edit().putString(KEY_TOKEN, token).apply()
                    Toast.makeText(ctx, "Token salvo", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Limpar") { _, _ ->
                    prefs.edit().remove(KEY_TOKEN).apply()
                    Toast.makeText(ctx, "Token removido", Toast.LENGTH_SHORT).show()
                }
                .show()
        }
    }

    companion object {
        const val PREFS_NAME = "tomato_plugin_prefs"
        const val KEY_TOKEN = "bearer_token"

        fun getToken(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_TOKEN, "").orEmpty().trim()
        }
    }
}

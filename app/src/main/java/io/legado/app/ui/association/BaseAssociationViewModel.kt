package io.legado.app.ui.association

import android.app.Application
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.utils.inputStream
import io.legado.app.utils.readText

abstract class BaseAssociationViewModel(application: Application) : BaseViewModel(application) {

    val successLive = MutableLiveData<Pair<String, String>>()
    val errorLive = MutableLiveData<String>()

    fun importJson(uri: Uri) {
        val detectedType = uri.inputStream(context).getOrNull()?.use {
            ImportSourceTypeDetector.detect(it).detectedType
        } ?: ImportSourceType.UNKNOWN
        when (detectedType) {
            ImportSourceType.BOOK_SOURCE,
            ImportSourceType.SOURCE_URLS ->
                successLive.postValue(Pair("bookSource", uri.toString()))
            ImportSourceType.RSS_SOURCE ->
                successLive.postValue(Pair("rssSource", uri.toString()))
            ImportSourceType.MIXED ->
                errorLive.postValue(context.getString(R.string.import_source_type_mixed))
            ImportSourceType.UNKNOWN ->
                importJson(uri.readText(context))
        }
    }

    private fun importJson(json: String) {
        //暂时根据文件内容判断属于什么
        when {
            json.contains("pattern") ->
                successLive.postValue(Pair("replaceRule", json))
            json.contains("themeName") ->
                successLive.postValue(Pair("theme", json))
            json.contains("urlRule") && json.contains("showRule") ->
                successLive.postValue(Pair("dictRule", json))
            json.contains("name") && json.contains("rule") ->
                successLive.postValue(Pair("txtRule", json))
            json.contains("name") && json.contains("url") ->
                successLive.postValue(Pair("httpTts", json))
            else -> errorLive.postValue("格式不对")
        }
    }

}
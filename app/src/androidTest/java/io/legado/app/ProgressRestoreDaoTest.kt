package io.legado.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.constant.BookType
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProgressRestoreDaoTest {
    @Test fun restoresOnlyProgressForMatchingShelfBooks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.bookDao
            val local = Book(
                bookUrl = "content://local/book", name = "甲", author = "作者", group = 4,
                totalChapterNum = 8, syncTime = 123, readConfig = Book.ReadConfig(pageAnim = 2)
            )
            dao.insert(local, local.copy(bookUrl = "temp", name = "临时", type = BookType.text or BookType.notShelf))
            assertEquals(0, dao.restoreProgress("甲", "其他作者", 1, 2, null, 10))
            assertEquals(0, dao.restoreProgress("未导入", "作者", 1, 2, null, 10))
            assertEquals(0, dao.restoreProgress("临时", "作者", 1, 2, null, 10))
            assertEquals(0, dao.restoreProgress("甲", "作者", 8, 2, null, 10))
            assertEquals(1, dao.restoreProgress("甲", "作者", 3, 20, "第四章", 11))
            val restored = requireNotNull(dao.getBook(local.bookUrl))
            assertEquals(BookProgress("甲", "作者", 3, 20, 11, "第四章"), BookProgress(restored))
            assertEquals(local.readConfig, restored.readConfig)
            assertEquals(local.group, restored.group)
            assertEquals(local.syncTime, restored.syncTime)
            assertEquals(2, dao.allBookCount)
        } finally {
            db.close()
        }
    }
}

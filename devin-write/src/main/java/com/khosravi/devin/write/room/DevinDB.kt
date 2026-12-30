package com.khosravi.devin.write.room

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [LogTable::class, ClientTable::class, MetaIndexTable::class], version = 4)
abstract class DevinDB : RoomDatabase() {

    abstract fun logDao(): LogDao
    abstract fun clientDao(): ClientDao
    abstract fun metaIndexDao(): MetaIndexDao

    companion object {
        private var sInstance: DevinDB? = null
        private var inAppInstance: DevinDB? = null
        private const val DB_NAME = "db_devin"

        @Synchronized
        internal fun getInAppInstance(context: Context): DevinDB =
            inAppInstance ?: create(context, "db_devin_in_app").also { inAppInstance = it }

        @Synchronized
        fun getInstance(context: Context): DevinDB =
            sInstance ?: create(context, DB_NAME).also { sInstance = it }

        private fun create(context: Context, name: String): DevinDB =
            Room.databaseBuilder(context.applicationContext, DevinDB::class.java, name)
                .fallbackToDestructiveMigration()
                .build()
    }
}

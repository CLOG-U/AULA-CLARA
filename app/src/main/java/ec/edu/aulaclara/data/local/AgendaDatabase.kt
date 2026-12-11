package ec.edu.aulaclara.data.local

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "accounts", indices = [Index(value = ["email"], unique = true),
    Index(value = ["institutionalId"], unique = true)])
internal data class AccountEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String, val email: String, val salt: String, val passwordHash: String,
    val theme: String = "Sistema", val reminders: Boolean = false, val deliveryOrder: String = "DATE",
    val institutionalId: String? = null, val institutionalLogin: String? = null, val moodleCache: String? = null,
)

@Entity(tableName = "session")
internal data class SessionEntity(@PrimaryKey val id: Int = 1, val accountId: Long?)

@Entity(tableName = "subjects", foreignKeys = [ForeignKey(
    entity = AccountEntity::class, parentColumns = ["id"], childColumns = ["owner"], onDelete = ForeignKey.CASCADE,
)], indices = [Index("owner")])
internal data class SubjectEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0,
    val owner: Long, val name: String, val color: Int)

@Entity(tableName = "types", foreignKeys = [ForeignKey(
    entity = AccountEntity::class, parentColumns = ["id"], childColumns = ["owner"], onDelete = ForeignKey.CASCADE,
)], indices = [Index("owner")])
internal data class TypeEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0,
    val owner: Long, val name: String)

@Entity(tableName = "deliveries", foreignKeys = [
    ForeignKey(entity = AccountEntity::class, parentColumns = ["id"], childColumns = ["owner"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = SubjectEntity::class, parentColumns = ["id"], childColumns = ["subjectId"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = TypeEntity::class, parentColumns = ["id"], childColumns = ["typeId"], onDelete = ForeignKey.RESTRICT),
], indices = [Index("owner"), Index("subjectId"), Index("typeId")])
internal data class DeliveryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val owner: Long, val title: String,
    val subjectId: Long, val typeId: Long, val due: String, val priority: String,
    val notes: String, val completed: Boolean,
)

internal data class AccountSnapshot(
    @Embedded val account: AccountEntity,
    @Relation(parentColumn = "id", entityColumn = "owner") val subjects: List<SubjectEntity>,
    @Relation(parentColumn = "id", entityColumn = "owner") val types: List<TypeEntity>,
    @Relation(parentColumn = "id", entityColumn = "owner") val deliveries: List<DeliveryEntity>,
)

@Dao
internal interface AgendaDao {
    @Transaction
    @Query("SELECT * FROM accounts WHERE id = (SELECT accountId FROM session WHERE id = 1)")
    fun observeActive(): Flow<AccountSnapshot?>
    @Transaction
    @Query("SELECT * FROM accounts WHERE id = (SELECT accountId FROM session WHERE id = 1)")
    fun active(): AccountSnapshot?
    @Query("SELECT * FROM accounts WHERE email = :email") fun account(email: String): AccountEntity?
    @Query("SELECT * FROM accounts WHERE institutionalId = :id") fun institutionalAccount(id: String): AccountEntity?
    @Insert fun insertAccount(value: AccountEntity): Long
    @Update fun updateAccount(value: AccountEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun session(value: SessionEntity)
    @Insert fun insertSubject(value: SubjectEntity): Long
    @Update fun updateSubject(value: SubjectEntity)
    @Delete fun deleteSubject(value: SubjectEntity)
    @Insert fun insertType(value: TypeEntity): Long
    @Update fun updateType(value: TypeEntity)
    @Delete fun deleteType(value: TypeEntity)
    @Insert fun insertDelivery(value: DeliveryEntity): Long
    @Update fun updateDelivery(value: DeliveryEntity)
    @Delete fun deleteDelivery(value: DeliveryEntity)
}

@Database(entities = [AccountEntity::class, SessionEntity::class, SubjectEntity::class,
    TypeEntity::class, DeliveryEntity::class], version = 2, exportSchema = true)
internal abstract class AgendaDatabase : RoomDatabase() {
    abstract fun agendaDao(): AgendaDao
    companion object {
        private val institutionalMigration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE accounts ADD COLUMN institutionalId TEXT")
                db.execSQL("ALTER TABLE accounts ADD COLUMN institutionalLogin TEXT")
                db.execSQL("ALTER TABLE accounts ADD COLUMN moodleCache TEXT")
                db.execSQL("CREATE UNIQUE INDEX index_accounts_institutionalId ON accounts(institutionalId)")
                db.execSQL("UPDATE session SET accountId = NULL WHERE accountId IN (SELECT id FROM accounts WHERE email = 'demo@aula-clara.local')")
            }
        }
        fun open(context: Context, name: String = "aula-clara.db"): AgendaDatabase =
            Room.databaseBuilder(context.applicationContext, AgendaDatabase::class.java, name)
                .addMigrations(institutionalMigration).build()
    }
}

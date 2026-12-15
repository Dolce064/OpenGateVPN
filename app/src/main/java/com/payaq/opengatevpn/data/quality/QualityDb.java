package com.payaq.opengatevpn.data.quality;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.room.*;
import java.util.List;

@Database(entities = {QualityDb.Attempt.class, QualityDb.ServerRow.class,
        QualityDb.ConfigRow.class}, version = 1, exportSchema = false)
public abstract class QualityDb extends RoomDatabase {
    private static volatile QualityDb instance;
    public static synchronized QualityDb get(Context context) {
        if (instance == null) {
            instance = Room.databaseBuilder(context.getApplicationContext(),
                    QualityDb.class, "smartgate-quality.db").build();
        }
        return instance;
    }
    public abstract Store store();

    @Entity(tableName = "attempts", indices = {@Index("configKey"), @Index("timeMs")})
    public static class Attempt {
        @PrimaryKey(autoGenerate = true) public long id;
        @NonNull public String configKey = "";
        @NonNull public String network = "";
        @NonNull public String result = "";
        @NonNull public String reason = "";
        public long timeMs;
        public long elapsedMs;
    }
    @Entity(tableName = "servers")
    public static class ServerRow {
        @PrimaryKey @NonNull public String key = "";
        @NonNull public String metadata = "";
        public long fetchedAt;
    }
    @Entity(tableName = "configs")
    public static class ConfigRow {
        @PrimaryKey @NonNull public String key = "";
        @NonNull public String data = "";
    }
    @Dao
    public abstract static class Store {
        @Insert public abstract void add(Attempt row);
        @Query("SELECT * FROM attempts WHERE timeMs >= :since ORDER BY timeMs DESC, id DESC")
        public abstract List<Attempt> recent(long since);
        @Query("DELETE FROM attempts WHERE timeMs < :before")
        public abstract void prune(long before);
        @Query("SELECT * FROM servers ORDER BY fetchedAt DESC")
        public abstract List<ServerRow> servers();
        @Query("SELECT * FROM configs") public abstract List<ConfigRow> configs();
        @Insert(onConflict = OnConflictStrategy.REPLACE) public abstract void putServers(List<ServerRow> rows);
        @Insert(onConflict = OnConflictStrategy.REPLACE) public abstract void putConfigs(List<ConfigRow> rows);
        @Query("DELETE FROM servers") public abstract void clearServers();
        @Query("DELETE FROM configs") public abstract void clearConfigs();
        @Transaction public void replace(List<ServerRow> servers, List<ConfigRow> configs) {
            clearServers(); clearConfigs(); putServers(servers); putConfigs(configs);
        }
    }
}

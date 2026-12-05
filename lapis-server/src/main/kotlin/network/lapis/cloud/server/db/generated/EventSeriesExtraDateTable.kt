// Hand-maintained like EventSeriesTable (its parent has a self-FK and is not codegen-generated) -- see 39-events.kuml.kts, V1.9.356 addendum.

package network.lapis.cloud.server.db.generated

import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime

public object EventSeriesExtraDateTable : Table("event_series_extra_date") {
    public val seriesId: Column<Uuid> = reference("series_id", EventSeriesTable.id)
    public val localStart: Column<LocalDateTime> = datetime("local_start")
    public val createdAt: Column<LocalDateTime> = datetime("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(seriesId, localStart)
}

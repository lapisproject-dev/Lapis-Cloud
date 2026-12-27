package network.lapis.cloud.server.accounting.receipts

import network.lapis.cloud.server.db.generated.DocumentTable
import network.lapis.cloud.server.db.generated.DocumentVersionTable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File

/** V1.9.400 -- the ARCHIVED bytes of an issued receipt (downloads and letters never regenerate). Inside the caller's transaction. */
internal object CollectiveReceiptDocuments {
    fun readPdf(
        storageRoot: File,
        row: ResultRow,
    ): ByteArray? {
        val documentId = row[CollectiveReceiptTable.documentId] ?: return null
        val versionId =
            DocumentTable
                .selectAll()
                .where { DocumentTable.id eq documentId }
                .singleOrNull()
                ?.get(DocumentTable.currentVersionId) ?: return null
        val key =
            DocumentVersionTable
                .selectAll()
                .where { DocumentVersionTable.id eq versionId }
                .singleOrNull()
                ?.get(DocumentVersionTable.storageKey) ?: return null
        val file = storageRoot.resolve(key)
        return if (file.isFile) file.readBytes() else null
    }
}

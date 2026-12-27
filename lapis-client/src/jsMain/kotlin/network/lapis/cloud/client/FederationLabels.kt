package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.FederationEventType
import network.lapis.cloud.shared.domain.FederationRelationshipStatus
import network.lapis.cloud.shared.domain.TrustAnchorEventType
import network.lapis.cloud.shared.domain.TrustAnchorSigningKeyStatus
import network.lapis.cloud.shared.domain.TrustChainReason
import network.lapis.cloud.shared.rpc.FederationRefusalCode

/*
 * V1.9.403 -- the sentences and labels of the federation administration page. Every value of every enum has its own sentence (exhaustive
 * `when`: a new value does not compile without a text). The sentences are full phrases, so that no translation has to serve two meanings.
 */

internal fun federationStatusLabel(status: FederationRelationshipStatus): String =
    when (status) {
        FederationRelationshipStatus.PENDING -> gettext("Verbindung angefragt")
        FederationRelationshipStatus.ACTIVE -> gettext("Verbindung aktiv")
        FederationRelationshipStatus.REJECTED -> gettext("Anfrage abgelehnt")
        FederationRelationshipStatus.UNDONE -> gettext("Verbindung beendet")
    }

internal fun federationStatusColor(status: FederationRelationshipStatus): String =
    when (status) {
        FederationRelationshipStatus.PENDING -> "warning"
        FederationRelationshipStatus.ACTIVE -> "success"
        FederationRelationshipStatus.REJECTED, FederationRelationshipStatus.UNDONE -> "secondary"
    }

internal fun federationEventLabel(type: FederationEventType): String =
    when (type) {
        FederationEventType.FOLLOW_SENT -> gettext("Anfrage gesendet")
        FederationEventType.FOLLOW_RECEIVED -> gettext("Anfrage empfangen")
        FederationEventType.ACCEPT_SENT -> gettext("Zusage gesendet")
        FederationEventType.ACCEPT_RECEIVED -> gettext("Zusage empfangen")
        FederationEventType.REJECT_SENT -> gettext("Ablehnung gesendet")
        FederationEventType.REJECT_RECEIVED -> gettext("Ablehnung empfangen")
        FederationEventType.UNDO_SENT -> gettext("Beendigung gesendet")
        FederationEventType.UNDO_RECEIVED -> gettext("Beendigung empfangen")
    }

internal fun trustKeyStatusLabel(status: TrustAnchorSigningKeyStatus): String =
    when (status) {
        TrustAnchorSigningKeyStatus.ACTIVE -> gettext("Schlüssel aktiv")
        TrustAnchorSigningKeyStatus.RETIRED -> gettext("Schlüssel abgelöst")
        TrustAnchorSigningKeyStatus.REVOKED -> gettext("Schlüssel widerrufen")
    }

internal fun trustKeyStatusColor(status: TrustAnchorSigningKeyStatus): String =
    when (status) {
        TrustAnchorSigningKeyStatus.ACTIVE -> "success"
        TrustAnchorSigningKeyStatus.RETIRED -> "secondary"
        TrustAnchorSigningKeyStatus.REVOKED -> "danger"
    }

internal fun trustEventLabel(type: TrustAnchorEventType): String =
    when (type) {
        TrustAnchorEventType.KEY_PROVISIONED -> gettext("Erster Signaturschlüssel erzeugt")
        TrustAnchorEventType.KEY_ROTATED -> gettext("Neuer Signaturschlüssel")
        TrustAnchorEventType.KEY_REVOKED -> gettext("Signaturschlüssel widerrufen")
        TrustAnchorEventType.POOL_MEMBER_ADDED -> gettext("Server bestätigt")
        TrustAnchorEventType.POOL_MEMBER_REMOVED -> gettext("Bestätigung entfernt")
        TrustAnchorEventType.TRUSTED_ANCHOR_ADDED -> gettext("Vertrauensanker anerkannt")
        TrustAnchorEventType.TRUSTED_ANCHOR_REMOVED -> gettext("Anerkennung entfernt")
    }

internal fun federationRefusalText(code: FederationRefusalCode): String =
    when (code) {
        FederationRefusalCode.UNSAFE_URL ->
            gettext("Diese Adresse ist nicht zulässig. Erlaubt sind öffentliche HTTPS-Adressen mit einem Servernamen.")
        FederationRefusalCode.TOO_LONG -> gettext("Diese Adresse ist zu lang.")
        FederationRefusalCode.SELF -> gettext("Das ist die Adresse dieses Servers.")
        FederationRefusalCode.ACTOR_MISMATCH -> gettext("Der andere Server nennt eine andere Kennung als die eingegebene Adresse.")
        FederationRefusalCode.INBOX_FOREIGN_HOST -> gettext("Der andere Server nennt ein Postfach auf einem fremden Server.")
        FederationRefusalCode.UNREACHABLE -> gettext("Der andere Server konnte nicht gelesen werden. Bitte prüfen Sie die Adresse.")
        FederationRefusalCode.DUPLICATE -> gettext("Diesen Eintrag gibt es bereits.")
        FederationRefusalCode.NOT_ALLOWED_STATE ->
            gettext("Das ist in diesem Zustand nicht mehr möglich. Bitte aktualisieren Sie die Ansicht.")
        FederationRefusalCode.RATE_LIMITED -> gettext("Zu viele Anfragen. Bitte versuchen Sie es später erneut.")
        FederationRefusalCode.TIMEOUT -> gettext("Die Anfrage hat zu lange gedauert.")
        FederationRefusalCode.LIMIT_REACHED -> gettext("Die Höchstzahl an Einträgen ist erreicht.")
        FederationRefusalCode.NOT_FOUND -> gettext("Diesen Eintrag gibt es nicht mehr.")
    }

internal fun trustChainReasonText(reason: TrustChainReason): String =
    when (reason) {
        TrustChainReason.NO_TRUSTED_ANCHORS -> gettext("Sie haben noch keinen Vertrauensanker anerkannt.")
        TrustChainReason.NOT_LISTED -> gettext("Kein anerkannter Vertrauensanker führt diesen Server.")
        TrustChainReason.UNREACHABLE -> gettext("Ein Vertrauensanker war nicht erreichbar.")
        TrustChainReason.INVALID_SIGNATURE -> gettext("Die Angaben eines Vertrauensankers ließen sich nicht prüfen.")
        TrustChainReason.EXPIRED -> gettext("Die Angaben eines Vertrauensankers sind abgelaufen.")
        TrustChainReason.TIMEOUT -> gettext("Die Prüfung hat zu lange gedauert.")
        TrustChainReason.RATE_LIMITED -> gettext("Zu viele Prüfungen. Bitte versuchen Sie es in einer Minute erneut.")
        TrustChainReason.UNSAFE_ADDRESS -> gettext("Die Adresse eines Vertrauensankers ist nicht zulässig.")
    }

/** The host as shown: the ASCII spelling, plus the Unicode one in parentheses for internationalised names. Foreign data, never markup. */
internal fun federationHostText(
    ascii: String,
    unicode: String?,
    fallback: String,
): String {
    val host = ascii.ifBlank { fallback }
    return if (unicode == null) host else "$host ($unicode)"
}

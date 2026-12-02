package com.flavors.repository;

import com.flavors.dto.OfferSuggestionResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OfferSuggestionRepository {

    private static final RowMapper<OfferSuggestionResponse> MAP = (row, index) -> new OfferSuggestionResponse(
            row.getLong("campaign_id"), row.getLong("creator_id"), row.getString("suggestion_text"),
            row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());

    private final JdbcClient jdbc;

    public OfferSuggestionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<OfferSuggestionResponse> find(long campaignId, Long creatorId) {
        if (creatorId == null) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT campaign_id, creator_id, suggestion_text, created_at, updated_at
                FROM offer_suggestion WHERE campaign_id = :campaignId AND creator_id = :creatorId
                """).param("campaignId", campaignId).param("creatorId", creatorId).query(MAP).optional();
    }

    public OfferSuggestionResponse save(long campaignId, long creatorId, String text, Instant now) {
        return jdbc.sql("""
                INSERT INTO offer_suggestion (campaign_id, creator_id, suggestion_text, created_at, updated_at)
                VALUES (:campaignId, :creatorId, :text, :now, :now)
                ON CONFLICT (campaign_id) DO UPDATE SET
                    creator_id = EXCLUDED.creator_id,
                    suggestion_text = EXCLUDED.suggestion_text,
                    created_at = CASE WHEN offer_suggestion.creator_id = EXCLUDED.creator_id
                                      THEN offer_suggestion.created_at ELSE EXCLUDED.created_at END,
                    updated_at = EXCLUDED.updated_at
                RETURNING campaign_id, creator_id, suggestion_text, created_at, updated_at
                """).param("campaignId", campaignId).param("creatorId", creatorId)
                .param("text", text).param("now", Timestamp.from(now)).query(MAP).single();
    }
}

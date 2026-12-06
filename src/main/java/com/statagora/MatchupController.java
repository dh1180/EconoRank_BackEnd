package com.statagora;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/matchups")
class MatchupController {
  private static final java.util.regex.Pattern TOPIC_PATTERN =
      java.util.regex.Pattern.compile("^[a-zA-Z0-9:._\\-]{2,80}$");
  private static final String VOTE_SALT = "econorank-matchup-v2";

  private final JdbcTemplate db;
  private final RequestLimits limits;
  private final GeoCountryService geo;

  MatchupController(JdbcTemplate db, RequestLimits limits, GeoCountryService geo) {
    this.db = db;
    this.limits = limits;
    this.geo = geo;
  }

  record VoteInput(
      @NotBlank @Size(max = 40) @Pattern(regexp = "^[A-Za-z0-9._\\-]{1,40}$") String choice) {}

  record CommentInput(
      @NotBlank @Size(max = 500) String body,
      @Size(max = 40) String guestName,
      @Pattern(regexp = "^[a-z]{2}(?:-[a-z]{2,4})?$") String language) {}

  private void validateTopic(String topicKey) {
    if (topicKey == null || !TOPIC_PATTERN.matcher(topicKey).matches()) {
      throw ApiErrors.bad("Invalid topic key");
    }
  }

  private String voterKey(Principal principal, HttpServletRequest request) {
    String raw =
        principal != null
            ? "member:" + principal.getName()
            : "ip:"
                + clientIp(request)
                + "|"
                + Objects.toString(request.getHeader("User-Agent"), "").substring(
                    0, Math.min(80, Objects.toString(request.getHeader("User-Agent"), "").length()));
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest((VOTE_SALT + "|" + raw).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private String clientIp(HttpServletRequest req) {
    String xff = req.getHeader("X-Forwarded-For");
    if (xff != null && !xff.isBlank()) {
      return xff.split(",")[0].trim();
    }
    return Objects.toString(req.getRemoteAddr(), "0.0.0.0");
  }

  private Map<String, Object> pollSnapshot(String topicKey, String vKey) {
    Map<String, Long> counts = new LinkedHashMap<>();
    long total = 0;
    for (var row :
        db.queryForList(
            "SELECT choice, COUNT(*) AS cnt FROM matchup_vote WHERE topic_key=? GROUP BY choice",
            topicKey)) {
      String ch = Objects.toString(row.get("choice"), "");
      long cnt = ((Number) row.get("cnt")).longValue();
      counts.put(ch, cnt);
      total += cnt;
    }
    var mine =
        db.queryForList(
            "SELECT choice FROM matchup_vote WHERE topic_key=? AND voter_key=?", topicKey, vKey);
    String myChoice = mine.isEmpty() ? null : Objects.toString(mine.get(0).get("choice"), null);

    var comments =
        db.queryForList(
            """
            SELECT c.id, c.body, c.language, c.created_at AS "createdAt",
                   COALESCE(m.display_name, c.guest_name, 'Anonymous') AS "author",
                   COALESCE(m.country_code, c.country_code) AS "countryCode",
                   (c.author_id IS NULL) AS "anonymous"
            FROM matchup_comment c
            LEFT JOIN member m ON m.id = c.author_id
            WHERE c.topic_key = ? AND c.status = 'VISIBLE'
            ORDER BY c.created_at DESC
            LIMIT 30
            """,
            topicKey);

    Map<String, Object> res = new LinkedHashMap<>();
    res.put("topicKey", topicKey);
    res.put("counts", counts);
    res.put("totalVotes", total);
    res.put("myChoice", myChoice);
    res.put("comments", comments);
    return res;
  }

  @GetMapping("/{topicKey}")
  Map<String, Object> get(@PathVariable String topicKey, Principal principal, HttpServletRequest req) {
    validateTopic(topicKey);
    return pollSnapshot(topicKey, voterKey(principal, req));
  }

  @PostMapping("/{topicKey}/vote")
  Map<String, Object> vote(
      @PathVariable String topicKey,
      @Valid @RequestBody VoteInput input,
      Principal principal,
      HttpServletRequest req) {
    validateTopic(topicKey);
    limits.check("matchup-vote:" + clientIp(req), 40, 60);
    String vKey = voterKey(principal, req);
    int updated =
        db.update(
            "UPDATE matchup_vote SET choice=?, created_at=CURRENT_TIMESTAMP WHERE topic_key=? AND"
                + " voter_key=?",
            input.choice(),
            topicKey,
            vKey);
    if (updated == 0) {
      db.update(
          "INSERT INTO matchup_vote(topic_key, voter_key, choice) VALUES (?, ?, ?)",
          topicKey,
          vKey,
          input.choice());
    }
    return pollSnapshot(topicKey, vKey);
  }

  @PostMapping("/{topicKey}/comments")
  @ResponseStatus(HttpStatus.CREATED)
  Map<String, Object> addComment(
      @PathVariable String topicKey,
      @Valid @RequestBody CommentInput input,
      Principal principal,
      HttpServletRequest req) {
    validateTopic(topicKey);
    limits.check("matchup-comment:" + clientIp(req), 12, 300);
    String body = input.body().strip();
    if (body.isEmpty()) throw ApiErrors.bad("Comment cannot be empty");

    String lang = input.language() == null || input.language().isBlank() ? "en" : input.language();
    String id = UUID.randomUUID().toString();
    String authorId = principal != null ? principal.getName() : null;
    String countryCode;
    String guestName = null;
    if (authorId != null) {
      countryCode =
          db.queryForObject("SELECT country_code FROM member WHERE id=?", String.class, authorId);
    } else {
      countryCode = geo.detectCountryIso3(req);
      String rawGuest = input.guestName() == null ? "" : input.guestName().strip();
      guestName =
          !rawGuest.isEmpty()
              ? rawGuest
              : ("KOR".equals(countryCode) || lang.startsWith("ko"))
                  ? "ㅇㅇ"
                  : ("JPN".equals(countryCode) || lang.startsWith("ja"))
                      ? "名無し"
                      : "Anon";
    }

    db.update(
        "INSERT INTO matchup_comment(id, topic_key, author_id, guest_name, country_code, body,"
            + " language) VALUES (?, ?, ?, ?, ?, ?, ?)",
        id,
        topicKey,
        authorId,
        guestName,
        countryCode,
        body,
        lang);
    return pollSnapshot(topicKey, voterKey(principal, req));
  }
}

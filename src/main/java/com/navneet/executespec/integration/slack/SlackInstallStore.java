package com.navneet.executespec.integration.slack;

import java.util.UUID;

import com.navneet.executespec.integration.slack.model.OrgSlackIntegration;
import com.navneet.executespec.integration.slack.model.ProjectSlackChannelRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class SlackInstallStore {
  private final JdbcTemplate jdbc;
  private final ProjectSlackChannelRepository channels;

  @Transactional
  public UUID start(String org, String actor) {
    var nonce = UUID.randomUUID();
    jdbc.update("delete from slack_install_intent where expires_at<=now()");
    jdbc.update(
        "insert into slack_install_intent values(?,?,?,now()+interval '5 minutes')",
        nonce,
        org,
        actor);
    return nonce;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public String consume(UUID nonce, String org) {
    var actors =
        jdbc.queryForList(
            "delete from slack_install_intent where nonce=? and org_id=? and expires_at>now()"
                + " returning installer",
            String.class,
            nonce,
            org);
    if (actors.size() != 1) throw new IllegalArgumentException("Invalid or expired installation");
    return actors.getFirst();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void lock(String org) {
    jdbc.queryForObject(
        "select count(*) from pg_advisory_xact_lock(hashtextextended(?,1))", Long.class, org);
  }

  public void requireInstaller(String org, String actor) {
    var valid =
        jdbc.queryForObject(
            """
select exists(select 1 from app_user u where u.id=? and u.org_id=? and u.status='ACTIVE'
and (u.global_role='SUPER_ADMIN' or exists(select 1 from org_member m
where m.user_id=u.id and m.org_id=u.org_id and m.org_role='ORG_ADMIN')))
""",
            Boolean.class,
            actor,
            org);
    if (!Boolean.TRUE.equals(valid))
      throw new IllegalArgumentException("Installer no longer authorized");
  }

  @Transactional
  public void invalidate(OrgSlackIntegration observed) {
    String org = observed.getOrgId();
    lock(org);
    if (jdbc.update(
            "delete from org_slack_integration where id=? and org_id=? and generation=?",
            observed.getId(),
            org,
            observed.getGeneration())
        == 1) channels.deleteByOrgId(org);
  }
}

package com.navneet.executespec.deployment.preview.vm;

import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface PreviewRegistryRepository extends JpaRepository<PreviewRegistry, String> {

  List<PreviewRegistry> findByStatusIn(List<String> statuses);

  long countByStatus(String status);

  String REAPABLE =
      """
      (operation_until IS NULL OR operation_until <= clock_timestamp()) AND (
         (status IN ('active','unhealthy','deploying') AND expires_at <= clock_timestamp())
         OR status IN ('failed','gc_processing','tearing_down'))
      """;

  @Query(
      value = "SELECT * FROM preview_registry WHERE " + REAPABLE + " ORDER BY expires_at,id",
      nativeQuery = true)
  List<PreviewRegistry> reapable(Pageable page);

  @Modifying
  @Transactional
  @Query(
      value =
          """
          UPDATE preview_registry SET status='tearing_down',operation_id=:token,
            operation_until=clock_timestamp()+interval '15 minutes'
          WHERE id=:id AND (
            (:manual AND status IN ('active','unhealthy','deploying','failed'))
            OR
          """
              + REAPABLE
              + ")",
      nativeQuery = true)
  int claimTeardown(
      @Param("id") String id, @Param("token") UUID token, @Param("manual") boolean manual);

  @Modifying
  @Transactional
  @Query(
      value =
          """
UPDATE preview_registry SET status='torn_down', torn_down_at=clock_timestamp(),
    operation_id=NULL,operation_until=NULL,error_message=NULL
WHERE id=:id AND status='tearing_down' AND operation_id=:token AND operation_until>clock_timestamp()
""",
      nativeQuery = true)
  int completeTeardown(@Param("id") String id, @Param("token") UUID token);

  @Modifying
  @Transactional
  @Query(
      value =
          """
UPDATE preview_registry SET status='failed',error_message='Teardown requires reconciliation',
   operation_until=clock_timestamp()+interval '5 minutes'
WHERE id=:id AND status='tearing_down' AND operation_id=:token
""",
      nativeQuery = true)
  int retryTeardown(@Param("id") String id, @Param("token") UUID token);

  @Modifying
  @Transactional
  @Query(
      value =
          """
UPDATE preview_registry SET status=:status, healthy=:healthy,port=:port,deploy_duration_s=:seconds
WHERE id=:id AND status='deploying' AND expires_at>clock_timestamp()
""",
      nativeQuery = true)
  int finishDeploy(
      @Param("id") String id,
      @Param("status") String status,
      @Param("healthy") boolean healthy,
      @Param("port") int port,
      @Param("seconds") int seconds);

  @Modifying
  @Transactional
  @Query(
      value =
          """
          UPDATE preview_registry SET status='failed', error_message='Deploy requires cleanup'
          WHERE id=:id AND status IN ('deploying','torn_down')
          """,
      nativeQuery = true)
  int failDeployment(@Param("id") String id);

  @Modifying
  @Transactional
  @Query(
      value =
          """
UPDATE preview_registry SET operation_id=:token,operation_until=clock_timestamp()+interval '6 minutes'
WHERE id=:id AND status IN ('active','unhealthy','deploying')
  AND (operation_until IS NULL OR operation_until<=clock_timestamp())
""",
      nativeQuery = true)
  int claimExtension(@Param("id") String id, @Param("token") UUID token);

  @Modifying
  @Transactional
  @Query(
      value =
          """
UPDATE preview_registry SET operation_id=NULL,operation_until=NULL,
   expires_at=CASE WHEN :minutes>0 THEN greatest(clock_timestamp(),expires_at)+(:minutes * interval '1 minute')
                   ELSE expires_at END
WHERE id=:id AND operation_id=:token AND operation_until>clock_timestamp()
  AND status IN ('active','unhealthy','deploying')
""",
      nativeQuery = true)
  int finishExtension(
      @Param("id") String id, @Param("token") UUID token, @Param("minutes") int minutes);

  @Query(
      "SELECT AVG(p.deployDurationS) FROM PreviewRegistry p "
          + "WHERE p.deployDurationS IS NOT NULL "
          + "ORDER BY p.createdAt DESC LIMIT :n")
  Double avgDeployDurationLastN(@Param("n") int n);

  @Query(
      "SELECT p.vmId, COUNT(p) FROM PreviewRegistry p "
          + "WHERE p.status IN ('active', 'deploying', 'unhealthy') GROUP BY p.vmId")
  List<Object[]> countActiveByVm();
}

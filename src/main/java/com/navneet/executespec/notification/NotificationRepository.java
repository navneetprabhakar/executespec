package com.navneet.executespec.notification;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface NotificationRepository extends JpaRepository<Notification, String> {

  Page<Notification> findByUserIdOrderByCreatedAtDesc(String userId, Pageable pageable);

  long countByUserIdAndReadFalse(String userId);

  boolean existsByLinkAndType(String link, String type);

  @Modifying
  @Transactional
  @Query(
      value =
          """
          INSERT INTO notification(user_id,type,title,body,link,quota_month)
          VALUES (:user,'QUOTA_WARNING',:title,:body,:link,:month)
          ON CONFLICT (user_id,link,quota_month) WHERE quota_month IS NOT NULL DO NOTHING
          """,
      nativeQuery = true)
  int createQuotaWarning(
      @Param("user") String user,
      @Param("title") String title,
      @Param("body") String body,
      @Param("link") String link,
      @Param("month") String month);

  @Modifying
  @Transactional
  @Query("UPDATE Notification n SET n.read = true WHERE n.userId = :userId AND n.read = false")
  int markAllRead(@Param("userId") String userId);

  @Modifying
  @Transactional
  @Query("UPDATE Notification n SET n.read = true WHERE n.id = :id AND n.userId = :userId")
  int markRead(@Param("id") String id, @Param("userId") String userId);
}

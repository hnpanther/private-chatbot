package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ApiKey;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** Data access for {@link ApiKey} machine credentials. */
public interface ApiKeyRepository extends JpaRepository<ApiKey, Long> {

    Optional<ApiKey> findByKeyId(String keyId);

    List<ApiKey> findAllByOrderByCreatedAtDesc();
}

package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AppSetting;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** Data access for runtime {@link AppSetting} key-value entries. */
public interface AppSettingRepository extends JpaRepository<AppSetting, Long> {

    Optional<AppSetting> findBySettingKey(String settingKey);
}

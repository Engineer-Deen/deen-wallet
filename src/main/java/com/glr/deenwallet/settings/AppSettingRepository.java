package com.glr.deenwallet.settings;

import org.springframework.data.jpa.repository.JpaRepository;

/** Stores application settings by key. */
public interface AppSettingRepository extends JpaRepository<AppSetting, String> {
}

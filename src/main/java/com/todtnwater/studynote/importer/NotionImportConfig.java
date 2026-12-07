package com.todtnwater.studynote.importer;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class NotionImportConfig {

    @Bean(destroyMethod = "shutdown")
    public NotionImportExecutor notionImportExecutor() {
        return new NotionImportExecutor();
    }
}

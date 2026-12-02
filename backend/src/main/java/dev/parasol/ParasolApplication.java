package dev.parasol;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 启动本地 Web 工作台和可访问本地目标的调用链执行器。
 */
@SpringBootApplication
public class ParasolApplication {

    /**
     * 由 Java 进程入口调用，加载本地配置和数据库迁移后启动 HTTP 服务。
     * @param args Spring Boot 命令行配置
     */
    public static void main(String[] args) {
        // 容器准备完成后，工作台和 API 由同一个服务对外提供。
        SpringApplication.run(ParasolApplication.class, args);
    }
}

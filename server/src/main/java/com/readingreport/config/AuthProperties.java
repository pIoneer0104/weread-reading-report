package com.readingreport.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 登录相关参数。密钥只从环境变量注入，留空时启动期随机生成（重启后旧 token 失效）。
 */
@ConfigurationProperties(prefix = "auth")
public class AuthProperties {

    private String jwtSecret = "";
    private int tokenTtlHours = 72;
    private String aesKey = "";

    public String getJwtSecret() {
        return jwtSecret;
    }

    public void setJwtSecret(String jwtSecret) {
        this.jwtSecret = jwtSecret;
    }

    public int getTokenTtlHours() {
        return tokenTtlHours;
    }

    public void setTokenTtlHours(int tokenTtlHours) {
        this.tokenTtlHours = tokenTtlHours;
    }

    public String getAesKey() {
        return aesKey;
    }

    public void setAesKey(String aesKey) {
        this.aesKey = aesKey;
    }
}

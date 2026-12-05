# 部署到学生云服务器

目标：2 核 2G、Ubuntu 22.04、公网 IP 能直接打开首页并生成报告。

## 1. 买服务器与放行端口

- 阿里云 / 腾讯云「学生机」均可，系统选 Ubuntu 22.04。
- 安全组放行 `22`（SSH）、`80`（HTTP）。暂时不用 HTTPS 就不开 443。
- 记下公网 IP，后面用 `<IP>` 代指。

## 2. 装依赖

```bash
sudo apt update
sudo apt install -y openjdk-21-jre-headless mysql-server nginx
java -version   # 应为 21
```

## 3. 建库与导入表

```bash
sudo mysql
```

```sql
CREATE DATABASE reading_report DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'reading'@'127.0.0.1' IDENTIFIED BY '换成强密码';
GRANT ALL PRIVILEGES ON reading_report.* TO 'reading'@'127.0.0.1';
FLUSH PRIVILEGES;
EXIT;
```

把仓库里的 `sql/schema.sql` 传到服务器后导入：

```bash
mysql -uroot -p < schema.sql
```

## 4. 上传程序

本地打包：

```powershell
mvn -f server/pom.xml -DskipTests package
```

在服务器建目录并上传 jar：

```bash
sudo mkdir -p /opt/reading-report
sudo useradd -r -s /usr/sbin/nologin reading || true
sudo chown -R reading:reading /opt/reading-report
```

把 `server/target/reading-report-server-0.0.1-SNAPSHOT.jar` 上传为 `/opt/reading-report/app.jar`，把 `deploy/env.example` 上传为 `/opt/reading-report/env` 并填好：

```bash
sudo nano /opt/reading-report/env
sudo chmod 600 /opt/reading-report/env
```

必填：`WEREAD_API_KEY`、`DEEPSEEK_API_KEY`、`AUTH_JWT_SECRET`、`AUTH_AES_KEY`、`DB_USERNAME`、`DB_PASSWORD`，并设置 `APP_ENV=prod`、`DEBUG_ENABLED=false`。若误开 `DEBUG_ENABLED=true` 而 `APP_ENV` 不是 `local`，服务会直接拒绝启动。

生成两个密钥：

```bash
openssl rand -base64 32
```

## 5. 用 systemd 常驻

```bash
sudo cp deploy/reading-report.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now reading-report
sudo systemctl status reading-report
```

看日志：

```bash
sudo journalctl -u reading-report -f
```

## 6. Nginx 反向代理

```bash
sudo cp deploy/nginx.conf /etc/nginx/sites-available/reading-report
sudo ln -s /etc/nginx/sites-available/reading-report /etc/nginx/sites-enabled/
sudo rm -f /etc/nginx/sites-enabled/default
sudo nginx -t && sudo systemctl reload nginx
```

把 `nginx.conf` 里的 `server_name` 改成你的域名；没有域名就保留 `_` 或公网 IP。

## 7. 验证

```bash
curl -I http://<IP>/
```

浏览器打开 `http://<IP>/`，输入 Key，能生成报告即通过。分享卡片入口在报告页右上角「分享卡片」，短链形如 `http://<IP>/s/7aSvR2oC`，默认 30 天有效，卡片页底部可停止分享。

## 8. 上线检查清单

- [ ] `APP_ENV=prod`、`DEBUG_ENABLED=false`，`/debug/**` 全部关闭
- [ ] 分享短链为随机码，默认 30 天过期，可在卡片页停止分享
- [ ] `env` 权限 600，未提交到 Git
- [ ] MySQL 只监听 `127.0.0.1`
- [ ] 安全组只放行 22 / 80
- [ ] `AUTH_JWT_SECRET`、`AUTH_AES_KEY` 是固定值，重启后 token 不会失效
- [ ] 备份：`mysqldump reading_report > backup.sql`

## 9. 常见问题

- **502 Bad Gateway**：Java 没起来，先看 `journalctl -u reading-report -n 100`。
- **报告生成超时**：Nginx 的 `proxy_read_timeout` 已设 300s；若仍超时，检查 DeepSeek Key 与网络。
- **Key 解密失败**：`AUTH_AES_KEY` 变了，旧密文无法解密，重新登录绑定一次即可。

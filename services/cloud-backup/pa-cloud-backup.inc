# Isolated reverse proxy for Personal Assistant encrypted cloud backup (R2 / CR-028)
location /pa-backup/v1/ {
    proxy_pass http://127.0.0.1:3018/v1/;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_connect_timeout 5s;
    proxy_read_timeout 60s;
    proxy_send_timeout 60s;
    client_max_body_size 12m;
    include /etc/nginx/photo-security-headers.inc;
    add_header Cache-Control "private, no-store" always;
}

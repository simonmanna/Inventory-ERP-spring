# Setting up a company is a step for the server itself (127.0.0.1), never for the shop network.
location ~* ^/api/v1/organizations/bootstrap { return 404; }

location /api/ {
    # A variable, so the name is looked up for each request: after a power cut the containers may start in any order
    # and with other addresses.
    set $upstream http://api:3000;
    proxy_pass $upstream;
    proxy_http_version 1.1;
    proxy_set_header Host $http_host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_connect_timeout 5s;
    proxy_buffering off;
    proxy_read_timeout 3600s;
    # While the program starts, close the connection: the till then sees "no answer" and sells offline.
    error_page 502 504 = @starting;
}
location @starting { return 444; }

location = /status { return 302 /status/; }
location /status/ { alias /status/; index index.html; add_header Cache-Control "no-store"; }
# The shop's own certificate authority (public part), to install on each device.
location = /axen-shop.crt { alias /tls/ca.crt; default_type application/x-x509-ca-cert; }

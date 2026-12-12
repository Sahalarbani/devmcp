# DevMCP

Server MCP standalone untuk Android (root), pengganti DevBox MCP yang sebelumnya jalan sebagai Python di chroot DevBox. Protokol, nama tool, dan format respons sama persis dengan server lama, jadi klien `devbox-mcp.py` tetap jalan tanpa perubahan.

cloudflared terbundel di dalam APK. Server hanya listen di 127.0.0.1:8000 dan diekspos lewat Cloudflare Tunnel; `/mcp` wajib Bearer token.

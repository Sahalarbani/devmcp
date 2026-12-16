# Menghubungkan klien MCP standar ke DevMCP

DevMCP v0.5.0+ mendukung MCP resmi (Model Context Protocol,
transport Streamable HTTP stateless) di endpoint yang sama dengan
klien agen lama:

- URL: `https://devbox.sahalarbani.my.id/mcp`
- Auth: header `Authorization: Bearer <TOKEN_MCP>`
- Token MCP ada di app DevMCP tab Pengaturan > Token (tombol Salin).
  Token itu rahasia: jangan commit ke repo, jangan bagikan.
- Server HP harus jalan (tombol Start di tab Server) dan tunnel
  tersambung. Mode read-only / toggle keamanan di Pengaturan >
  Keamanan berlaku sama untuk klien MCP standar.

Versi protokol yang didukung: `2025-03-26`, `2025-06-18`,
`2025-11-25` (negosiasi di `initialize`). Stateless: tanpa session,
tanpa stream SSE server->client (GET /mcp membalas 405).

## Claude Code (.mcp.json)

Taruh di root proyek (atau konfigurasi user), ganti placeholder
token dengan token MCP dari app:

```json
{
  "mcpServers": {
    "devmcp": {
      "type": "http",
      "url": "https://devbox.sahalarbani.my.id/mcp",
      "headers": {
        "Authorization": "Bearer <TOKEN_MCP_DARI_APP>"
      }
    }
  }
}
```

Alternatif lewat CLI:

```sh
claude mcp add --transport http devmcp https://devbox.sahalarbani.my.id/mcp \
  --header "Authorization: Bearer <TOKEN_MCP_DARI_APP>"
```

## Format generik (klien MCP lain)

Klien MCP Streamable HTTP apa pun cukup diberi URL + header di
atas. Bentuk konfigurasi yang umum:

```json
{
  "mcpServers": {
    "devmcp": {
      "url": "https://devbox.sahalarbani.my.id/mcp",
      "headers": {
        "Authorization": "Bearer <TOKEN_MCP_DARI_APP>"
      }
    }
  }
}
```

## Tes manual pakai curl

```sh
TOKEN='<TOKEN_MCP_DARI_APP>'
curl -s https://devbox.sahalarbani.my.id/mcp \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"1.0"}}}'

curl -s https://devbox.sahalarbani.my.id/mcp \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}'
```

Hasil `tools/call` berbentuk standar: `content[0].text` berisi JSON
hasil tool, plus `structuredContent` objek yang sama, dan
`isError: true` bila tool gagal/ditolak gerbang keamanan.

## Contoh tool overlay (panel arahan, v0.6.0)

Panel arahan melayang di atas aplikasi lain. Syarat: user
mengaktifkan izin tampil di atas aplikasi lain di DevMCP tab
Pengaturan > Panel arahan. Kirim arahan + code, lalu baca balasan
user (tombol cepat Udah/Bingung/Error atau teks bebas):

```sh
# kirim arahan + code (tombol Salin code muncul di panel)
curl -s https://devbox.sahalarbani.my.id/mcp \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"overlay","arguments":{"action":"set_message","message":"Buat script baru lalu tempel code ini.","code":"print(\"halo\")"}}}'

# baca antrean balasan user (drain default true = dikosongkan)
curl -s https://devbox.sahalarbani.my.id/mcp \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"overlay","arguments":{"action":"replies"}}}'
```

Action lain: `show` {message?, code?}, `hide`, `clear_replies`,
`status`. `code:""` membersihkan code; code tidak diisi berarti
code lama dipertahankan.

# Funnel relay for claude.ai

Lets claude.ai's custom connector reach the Pocket Pantry connector running on a phone, which lives only on your
Tailscale network. Runs on a Mac that is on the same tailnet:

1. Register the phone's connector in Claude Code (`claude mcp add ...` from the app's connector screen).
2. Run `pantry_funnel_proxy.py` (the launchd plist in this folder keeps it running). It listens on 127.0.0.1:47640,
   accepts only `/<secret>/mcp`, injects the bearer token from `~/.claude.json`, and relays to the phone.
3. `tailscale funnel --bg 47640` publishes it at `https://<mac>.<tailnet>.ts.net/`.
4. In claude.ai: Settings → Connectors → Add custom connector, URL `https://<mac>.<tailnet>.ts.net/<secret>/mcp`.

The secret path is the credential. The Mac must be awake and the phone must have Tailscale and the connector on.

Testing from the Mac that runs the relay: MagicDNS resolves the Funnel hostname to the Mac's own tailnet address, so a
plain `curl https://<mac>.<tailnet>.ts.net/...` loops back through the kernel and the TLS handshake is reset. Pin the
ingress address instead (`dig +short <hostname>` from a non-MagicDNS resolver gives it):
`curl --resolve <hostname>:443:<ingress-ip> https://<hostname>/nope/mcp` should return 404.

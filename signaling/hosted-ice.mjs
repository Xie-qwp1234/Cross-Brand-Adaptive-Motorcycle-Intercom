import { createHmac } from "node:crypto";

function parseUrls(value, schemes) {
    return (value ?? "")
        .split(",")
        .map((item) => item.trim())
        .filter(Boolean)
        .map((item) => {
            const index = item.indexOf(":");
            const scheme = item.slice(0, index);
            if (index < 1 || !schemes.includes(scheme) || item.length > 256)
                throw new Error("Invalid ICE URL");
            const authority = item.slice(index + 1);
            const address = new URL("https://" + authority);
            if (
                !authority ||
                authority.startsWith("/") ||
                address.username ||
                address.password ||
                address.pathname !== "/" ||
                address.hash ||
                authority.includes("/") ||
                (address.search &&
                    (scheme.startsWith("stun") ||
                        !["?transport=udp", "?transport=tcp"].includes(
                            address.search,
                        )))
            ) {
                throw new Error("Invalid ICE URL");
            }
            return item;
        });
}

/** coturn REST credentials. The shared secret remains on the operator's servers. */
export function hostedIce(environment, clock = Date.now) {
    const stun = parseUrls(environment.STUN_URLS, ["stun", "stuns"]);
    const turn = parseUrls(environment.TURN_URLS, ["turn", "turns"]);
    const secret = environment.TURN_SHARED_SECRET ?? "";
    if (stun.length > 8 || turn.length > 8)
        throw new Error("Too many ICE URLs");
    if (
        (turn.length > 0 && secret.length < 32) ||
        (turn.length === 0 && secret)
    ) {
        throw new Error(
            "Configure TURN_URLS together with a TURN_SHARED_SECRET of at least 32 characters",
        );
    }
    return (peerId) => {
        const iceServers = stun.length ? [{ urls: stun }] : [];
        const expiry = Math.floor(clock() / 1000) + 12 * 60 * 60;
        if (turn.length) {
            const username = `${expiry}:${peerId}`;
            const credential = createHmac("sha1", secret)
                .update(username)
                .digest("base64");
            iceServers.push({ urls: turn, username, credential });
        }
        return { iceServers, expiresAtMs: turn.length ? expiry * 1000 : null };
    };
}

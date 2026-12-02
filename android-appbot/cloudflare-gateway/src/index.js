// Single-device development gateway. Not a public multi-tenant service.
export default {
 async fetch(request, env) {
  const url = new URL(request.url);
  if (url.pathname === "/health") return Response.json({gateway:true,configured:!!env.DEVICE_ORIGIN});
  if (!env.DEVICE_ORIGIN) return new Response("Device not configured",{status:503});
  const origin = new URL(env.DEVICE_ORIGIN);
  if (origin.protocol !== "https:" || origin.username || origin.password || !origin.hostname.endsWith(".trycloudflare.com")) return new Response("Invalid upstream",{status:503});
  // OAuth discovery and authorization must be implemented at the stable origin
  // before enabling public traffic. Do not forward credentials to a changing host.
  return new Response("Gateway provisioning incomplete",{status:503});
 }
};

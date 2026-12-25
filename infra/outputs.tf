output "frontend_url" {
  value       = module.frontend.url
  description = "Public frontend; browser API requests are proxied server-side to the private gateway."
}
output "private_gateway_url" {
  value       = module.gateway.url
  description = "Private ingress: a URL existing does not make it publicly reachable."
}

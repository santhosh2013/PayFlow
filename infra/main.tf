locals {
  databases = toset(["auth", "account", "transfer", "ledger", "notification", "reconciliation"])
  shared = {
    JWT_SECRET       = var.shared_secret_versions["JWT_SECRET"]
    INTERNAL_API_KEY = var.shared_secret_versions["INTERNAL_API_KEY"]
  }
}

resource "google_project_service" "apis" {
  for_each = toset([
    "compute.googleapis.com", "run.googleapis.com", "sqladmin.googleapis.com",
    "servicenetworking.googleapis.com", "secretmanager.googleapis.com",
    "redis.googleapis.com", "iam.googleapis.com"
  ])
  project            = var.project_id
  service            = each.value
  disable_on_destroy = false
}

module "network" {
  source     = "./modules/network"
  project_id = var.project_id
  region     = var.region
  depends_on = [google_project_service.apis]
}

module "cloudsql" {
  source              = "./modules/cloudsql"
  region              = var.region
  network_id          = module.network.network_id
  databases           = local.databases
  deletion_protection = var.deletion_protection
  depends_on          = [module.network]
}

module "messaging" {
  source              = "./modules/messaging"
  project_id          = var.project_id
  region              = var.region
  zone                = var.zone
  network_id          = module.network.network_id
  subnet_id           = module.network.subnet_id
  subnet_cidr         = module.network.subnet_cidr
  deletion_protection = var.deletion_protection
  depends_on          = [module.network]
}

module "core" {
  for_each            = toset(["auth", "account", "ledger", "notification"])
  source              = "./modules/cloudrun"
  project_id          = var.project_id
  region              = var.region
  name                = "${each.key}-service"
  image               = var.images["${each.key}-service"]
  network_id          = module.network.network_id
  subnet_id           = module.network.subnet_id
  deletion_protection = var.deletion_protection
  environment = merge({
    DB_URL  = "jdbc:postgresql://${module.cloudsql.private_ip}:5432/payflow_${each.key}"
    DB_USER = "payflow_${each.key}"
    }, each.key == "auth" ? { ADMIN_EMAIL = var.admin_email } : {},
  each.key == "notification" ? { KAFKA_BOOTSTRAP_SERVERS = module.messaging.kafka_bootstrap } : {})
  secrets = merge(local.shared, {
    DB_PASSWORD = module.cloudsql.password_secrets[each.key]
  }, each.key == "auth" ? { ADMIN_PASSWORD = var.shared_secret_versions["ADMIN_PASSWORD"] } : {})
  depends_on = [google_project_service.apis, module.cloudsql, module.messaging]
}

module "transfer" {
  source              = "./modules/cloudrun"
  project_id          = var.project_id
  region              = var.region
  name                = "transfer-service"
  image               = var.images["transfer-service"]
  network_id          = module.network.network_id
  subnet_id           = module.network.subnet_id
  deletion_protection = var.deletion_protection
  environment = {
    DB_URL                  = "jdbc:postgresql://${module.cloudsql.private_ip}:5432/payflow_transfer"
    DB_USER                 = "payflow_transfer"
    ACCOUNT_SERVICE_URL     = module.core["account"].url
    LEDGER_SERVICE_URL      = module.core["ledger"].url
    KAFKA_BOOTSTRAP_SERVERS = module.messaging.kafka_bootstrap
  }
  secrets = merge(local.shared, { DB_PASSWORD = module.cloudsql.password_secrets["transfer"] })
}

module "reconciliation" {
  source              = "./modules/cloudrun"
  project_id          = var.project_id
  region              = var.region
  name                = "reconciliation-service"
  image               = var.images["reconciliation-service"]
  network_id          = module.network.network_id
  subnet_id           = module.network.subnet_id
  deletion_protection = var.deletion_protection
  environment = {
    DB_URL               = "jdbc:postgresql://${module.cloudsql.private_ip}:5432/payflow_reconciliation"
    DB_USER              = "payflow_reconciliation"
    TRANSFER_SERVICE_URL = module.transfer.url
    LEDGER_SERVICE_URL   = module.core["ledger"].url
  }
  secrets = merge(local.shared, { DB_PASSWORD = module.cloudsql.password_secrets["reconciliation"] })
}

module "gateway" {
  source              = "./modules/cloudrun"
  project_id          = var.project_id
  region              = var.region
  name                = "gateway-service"
  image               = var.images["gateway-service"]
  network_id          = module.network.network_id
  subnet_id           = module.network.subnet_id
  deletion_protection = var.deletion_protection
  environment = {
    AUTH_SERVICE_URL           = module.core["auth"].url
    ACCOUNT_SERVICE_URL        = module.core["account"].url
    TRANSFER_SERVICE_URL       = module.transfer.url
    NOTIFICATION_SERVICE_URL   = module.core["notification"].url
    RECONCILIATION_SERVICE_URL = module.reconciliation.url
    REDIS_HOST                 = module.messaging.redis_host
    REDIS_PORT                 = "6379"
  }
  secrets = merge(local.shared, { REDIS_PASSWORD = module.messaging.redis_password_secret })
}

module "frontend" {
  source              = "./modules/cloudrun"
  project_id          = var.project_id
  region              = var.region
  name                = "frontend"
  image               = var.images["frontend"]
  network_id          = module.network.network_id
  subnet_id           = module.network.subnet_id
  deletion_protection = var.deletion_protection
  public              = true
  memory              = "256Mi"
  probe_path          = "/"
  environment         = { GATEWAY_URL = module.gateway.url }
  secrets             = {}
}

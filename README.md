# Arquitectura de Microservicios Multilenguaje con SQLite y Docker

Repositorio para la **MINIACTIVIDAD: Arquitectura de Microservicios con APIs Multilenguaje, SQLite y Docker**, optimizado para ejecutarse localmente y desplegarse en **AWS EC2 al menor costo posible** (Free Tier / instancia pequeña única con Docker Compose, sin servicios pagos extra).

## Arquitectura y Servicios

Cada microservicio corre en su propio contenedor, expone una API REST JSON en su puerto dedicado y mantiene **su propia base de datos SQLite aislada** en un volumen nombrado de Docker. Las imágenes son ligeras, multi-stage y compatibles con `linux/amd64` (x86_64) y `linux/arm64` (AWS Graviton).

| Servicio | Lenguaje / Runtime | Imagen Final | Puerto | Base de Datos | Volumen Docker | Límite RAM |
| :--- | :--- | :--- | :---: | :--- | :--- | :---: |
| `users-api` | Python 3.12 (FastAPI + Uvicorn) | `python:3.12-slim` | `8000` | `/data/users.db` | `users_data` | `160M` |
| `auth-api` | Java 21 (JDK HttpServer + sqlite-jdbc) | `eclipse-temurin:21-jre-alpine` | `8001` | `/data/auth.db` | `auth_data` | `256M` |
| `orders-api` | Go 1.23 (`net/http` + `modernc.org/sqlite`) | `alpine:3.20` | `8002` | `/data/orders.db` | `orders_data` | `96M` |
| `products-api` | JavaScript / Node.js 22 (Express + `node:sqlite`) | `node:22-alpine` | `8003` | `/data/products.db` | `products_data` | `160M` |
| `frontend` | HTML/JS estático (Panel de prueba unificado) | `nginx:1.27-alpine` | `8080` | *(Sin BD propia)* | *(Sin volumen)* | `32M` |

> **Consumo total real en ejecución:** ~105 MB de RAM entre los 5 contenedores juntos (límite máximo configurado: 704 MB), ideal para una sola instancia EC2 `t3.micro` (1 GB RAM) o `t4g.small` (2 GB RAM).
>
> **Panel Web interactivo:** Abre `http://localhost:8080` (o `http://<IP_PUBLICA_EC2>:8080` en AWS) para probar visualmente Login (`mc` / `admin123`), Usuarios, Productos y Pedidos contra los 4 microservicios.

---

## Estructura del Repositorio

```text
.
├── docker-compose.yml
├── .gitignore
├── README.md
├── users-api/          # Python (Puerto 8000)
│   ├── Dockerfile
│   ├── requirements.txt
│   └── main.py
├── auth-api/           # Java (Puerto 8001)
│   ├── Dockerfile
│   ├── pom.xml
│   └── src/main/java/com/microservices/auth/AuthApp.java
├── orders-api/         # Go (Puerto 8002)
│   ├── Dockerfile
│   ├── go.mod
│   ├── go.sum
│   └── main.go
├── products-api/       # JavaScript / Node.js (Puerto 8003)
│   ├── Dockerfile
│   ├── package.json
│   └── server.js
└── frontend/           # Panel Web ligero Nginx (Puerto 8080)
    ├── Dockerfile
    └── index.html
```

---

## Ejecución Local con Docker Compose

### Levantar todos los microservicios
```bash
docker compose up -d --build
```

### Verificar estado, logs y consumo de memoria
```bash
docker compose ps
docker stats --no-stream
docker compose logs -f
```

### Detener contenedores conservando los datos SQLite
```bash
docker compose down
```

### Volver a levantar (los datos persisten en los volúmenes nombrados)
```bash
docker compose up -d
```

### Eliminar también los volúmenes (reset completo de bases de datos)
```bash
docker compose down -v
```

---

## Pruebas de Endpoints con `curl`

Reemplaza `localhost` por la **IP pública de tu instancia EC2** cuando pruebes en AWS.

### 1. `users-api` (Python – Puerto `8000`)

```bash
# Health check
curl -s http://localhost:8000/health

# Crear usuario
curl -s -X POST http://localhost:8000/users \
  -H "Content-Type: application/json" \
  -d '{"name":"Ana Perez","email":"ana@example.com","password":"secret123","role":"admin"}'

# Listar usuarios
curl -s http://localhost:8000/users

# Obtener usuario por ID
curl -s http://localhost:8000/users/1

# Actualizar usuario
curl -s -X PUT http://localhost:8000/users/1 \
  -H "Content-Type: application/json" \
  -d '{"name":"Ana Perez Gomez","role":"manager"}'

# Eliminar usuario
curl -s -X DELETE http://localhost:8000/users/1
```

### 2. `auth-api` (Java – Puerto `8001`)

Al arrancar, el servicio siembra automáticamente el usuario de prueba `mc` con contraseña `admin123` en `/data/auth.db` y registra cada intento de login en la tabla `login_logs`.

```bash
# Health check y estado
curl -s http://localhost:8001/health
curl -s http://localhost:8001/auth/status

# Login válido (mc / admin123)
curl -s -X POST http://localhost:8001/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"mc","password":"admin123"}'

# Login inválido (retorna HTTP 401)
curl -s -X POST http://localhost:8001/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"mc","password":"wrongpassword"}'

# Consultar historial de intentos registrados en auth.db
curl -s http://localhost:8001/auth/logs
```

### 3. `orders-api` (Go – Puerto `8002`)

```bash
# Health check
curl -s http://localhost:8002/health

# Crear pedido
curl -s -X POST http://localhost:8002/orders \
  -H "Content-Type: application/json" \
  -d '{"user_id":1,"product_id":1,"quantity":2,"total":199.98,"status":"pending"}'

# Listar pedidos
curl -s http://localhost:8002/orders

# Obtener pedido por ID
curl -s http://localhost:8002/orders/1

# Actualizar pedido completo
curl -s -X PUT http://localhost:8002/orders/1 \
  -H "Content-Type: application/json" \
  -d '{"quantity":3,"total":299.97}'

# Actualizar solo el estado (pending | confirmed | shipped | delivered | cancelled)
curl -s -X PATCH http://localhost:8002/orders/1/status \
  -H "Content-Type: application/json" \
  -d '{"status":"shipped"}'

# Eliminar pedido
curl -s -X DELETE http://localhost:8002/orders/1
```

### 4. `products-api` (JavaScript – Puerto `8003`)

```bash
# Health check
curl -s http://localhost:8003/health

# Crear producto
curl -s -X POST http://localhost:8003/products \
  -H "Content-Type: application/json" \
  -d '{"name":"Teclado Mecanico","description":"Switch Tactil RGB","price":99.99,"stock":25}'

# Listar productos
curl -s http://localhost:8003/products

# Obtener producto por ID
curl -s http://localhost:8003/products/1

# Actualizar producto
curl -s -X PUT http://localhost:8003/products/1 \
  -H "Content-Type: application/json" \
  -d '{"price":89.99,"stock":20}'

# Eliminar producto
curl -s -X DELETE http://localhost:8003/products/1
```

---

## Despliegue económico en AWS (EC2 + Docker Compose)

Esta guía despliega toda la arquitectura en **una sola instancia EC2** sin usar RDS, ECS Fargate, ALB ni NAT Gateway, manteniendo el costo en **\$0 (AWS Free Tier)** o centavos por hora.

### 1. Lanzar la instancia EC2
1. Entra a la consola de **AWS EC2** → **Launch Instance**.
2. **AMI:** `Ubuntu Server 24.04 LTS` (64-bit x86 para `t3.micro`, o 64-bit ARM para `t4g.small`).
3. **Tipo de instancia:**
   - `t3.micro` (1 GB RAM, 2 vCPU – **Free Tier elegible**), o
   - `t4g.small` (2 GB RAM, 2 vCPU ARM64 – excelente relación costo/RAM si deseas más holgura durante el build).
4. **Key pair:** selecciona o crea una llave `.pem` para conectarte por SSH.
5. **Almacenamiento (EBS):** `20 GiB` volumen `gp3` (dentro de los 30 GB del Free Tier).

### 2. Configurar el Security Group
En las **Inbound rules** (reglas de entrada) del Security Group de la instancia, abre únicamente los puertos necesarios:

| Tipo | Protocolo | Puerto | Origen recomendado | Propósito |
| :--- | :---: | :---: | :--- | :--- |
| SSH | TCP | `22` | Tu IP (`My IP`) | Administración SSH |
| Custom TCP | TCP | `8000` | `0.0.0.0/0` (o tu IP) | `users-api` |
| Custom TCP | TCP | `8001` | `0.0.0.0/0` (o tu IP) | `auth-api` |
| Custom TCP | TCP | `8002` | `0.0.0.0/0` (o tu IP) | `orders-api` |
| Custom TCP | TCP | `8003` | `0.0.0.0/0` (o tu IP) | `products-api` |
| Custom TCP | TCP | `8080` | `0.0.0.0/0` (o tu IP) | Panel Web (`frontend`) |

### 3. Conectarse por SSH, crear Swap e instalar Docker + Docker Compose v2

Conéctate a la instancia:
```bash
ssh -i tu-llave.pem ubuntu@<IP_PUBLICA_EC2>
```

Configura **2 GB de swap** (fundamental en `t3.micro` de 1 GB RAM para que `mvn package` y `go build` no se queden sin memoria durante la compilación):
```bash
sudo fallocate -l 2G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
free -h
```

Instala Docker y el plugin Docker Compose v2 en Ubuntu 24.04:
```bash
sudo apt-get update
sudo apt-get install -y ca-certificates curl git
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc

echo \
  "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu \
  $(. /etc/os-release && echo "$VERSION_CODENAME") stable" | \
  sudo tee /etc/apt/sources.list.d/docker.list > /dev/null

sudo apt-get update
sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
sudo usermod -aG docker $USER
newgrp docker
```

### 4. Clonar el repositorio y levantar los microservicios

```bash
git clone https://github.com/Kakozzz/Microservices.git
cd Microservices
docker compose up -d --build
docker compose ps
docker stats --no-stream
```

Prueba desde tu máquina local usando la IP pública de EC2:
```bash
curl -s http://<IP_PUBLICA_EC2>:8000/health
curl -s http://<IP_PUBLICA_EC2>:8001/auth/status
curl -s http://<IP_PUBLICA_EC2>:8002/health
curl -s http://<IP_PUBLICA_EC2>:8003/health
```

### 5. Ahorro de costos al finalizar la evaluación
> **Importante:** Al terminar la demostración o evaluación, **detén (Stop)** o **termina (Terminate)** la instancia EC2 desde la consola de AWS (y elimina el volumen EBS si ya no lo necesitas) para evitar cualquier cobro inesperado por horas de cómputo o almacenamiento.

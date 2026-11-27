# Arquitectura de Microservicios con SQLite y Docker

Proyecto desarrollado para la miniactividad de arquitectura de microservicios. Consiste en cuatro APIs REST independientes hechas en distintos lenguajes de programación, donde cada una maneja su propia base de datos SQLite y corre en su propio contenedor Docker usando Docker Compose.

También se incluyó una interfaz web sencilla en el puerto `8080` para facilitar las pruebas de todos los servicios desde el navegador.

## Servicios implementados

| Servicio | Lenguaje | Puerto | Base de datos | Volumen | Función principal |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `users-api` | Python (FastAPI) | `8000` | `/data/users.db` | `users_data` | CRUD de usuarios |
| `auth-api` | Java 21 | `8001` | `/data/auth.db` | `auth_data` | Login, validación de credenciales y registro de accesos |
| `orders-api` | Go | `8002` | `/data/orders.db` | `orders_data` | CRUD de pedidos y cambio de estado |
| `products-api` | JavaScript (Node.js + Express) | `8003` | `/data/products.db` | `products_data` | CRUD de productos |
| `frontend` | HTML / JS (Nginx) | `8080` | No aplica | No aplica | Vista web para probar las 4 APIs |

Cada servicio crea su archivo `.db` y sus tablas de forma automática al iniciar por primera vez. Ningún contenedor comparte base de datos ni volumen con los demás.

## Estructura del proyecto

```text
.
├── docker-compose.yml
├── README.md
├── users-api/
│   ├── Dockerfile
│   ├── requirements.txt
│   └── main.py
├── auth-api/
│   ├── Dockerfile
│   ├── pom.xml
│   └── src/main/java/com/microservices/auth/AuthApp.java
├── orders-api/
│   ├── Dockerfile
│   ├── go.mod
│   ├── go.sum
│   └── main.go
├── products-api/
│   ├── Dockerfile
│   ├── package.json
│   └── server.js
└── frontend/
    ├── Dockerfile
    └── index.html
```

## Cómo ejecutar el proyecto

1. Clonar el repositorio y entrar a la carpeta:
```bash
git clone https://github.com/Kakozzz/Microservices.git
cd Microservices
```

2. Construir las imágenes y levantar los contenedores en segundo plano:
```bash
docker compose up -d --build
```

3. Revisar que los contenedores estén corriendo y ver sus logs:
```bash
docker compose ps
docker compose logs -f
```

4. Para probar desde el navegador, abrir:
```text
http://localhost:8080
```

5. Para comprobar la persistencia de las bases de datos SQLite (apagar y volver a levantar sin perder los registros):
```bash
docker compose down
docker compose up -d
```

*(Si se quiere borrar todo incluyendo los datos guardados en los volúmenes, se usa `docker compose down -v`).*

## Pruebas de los endpoints con curl

### 1. Users API (Python - Puerto 8000)

Crear un usuario:
```bash
curl -X POST http://localhost:8000/users \
  -H "Content-Type: application/json" \
  -d '{"name":"Ana Perez","email":"ana@correo.com","password":"secret123","role":"admin"}'
```

Listar usuarios y buscar por ID:
```bash
curl http://localhost:8000/users
curl http://localhost:8000/users/1
```

Actualizar y eliminar un usuario:
```bash
curl -X PUT http://localhost:8000/users/1 \
  -H "Content-Type: application/json" \
  -d '{"name":"Ana Perez Gomez","role":"user"}'

curl -X DELETE http://localhost:8000/users/1
```

### 2. Auth API (Java - Puerto 8001)

Por defecto se inicializa el usuario `mc` con contraseña `admin123` para realizar pruebas.

Verificar estado del servicio:
```bash
curl http://localhost:8001/auth/status
```

Probar login válido e inválido:
```bash
curl -X POST http://localhost:8001/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"mc","password":"admin123"}'

curl -X POST http://localhost:8001/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"mc","password":"claveincorrecta"}'
```

Ver los intentos de login guardados en `auth.db`:
```bash
curl http://localhost:8001/auth/logs
```

### 3. Orders API (Go - Puerto 8002)

Crear un pedido:
```bash
curl -X POST http://localhost:8002/orders \
  -H "Content-Type: application/json" \
  -d '{"user_id":1,"product_id":1,"quantity":2,"total":199.98,"status":"pending"}'
```

Listar pedidos y consultar por ID:
```bash
curl http://localhost:8002/orders
curl http://localhost:8002/orders/1
```

Cambiar el estado de un pedido (`pending`, `confirmed`, `shipped`, `delivered`, `cancelled`) y eliminar:
```bash
curl -X PATCH http://localhost:8002/orders/1/status \
  -H "Content-Type: application/json" \
  -d '{"status":"shipped"}'

curl -X DELETE http://localhost:8002/orders/1
```

### 4. Products API (JavaScript - Puerto 8003)

Registrar un producto:
```bash
curl -X POST http://localhost:8003/products \
  -H "Content-Type: application/json" \
  -d '{"name":"Teclado Mecanico","description":"Switch rojo","price":85.50,"stock":15}'
```

Listar productos y consultar por ID:
```bash
curl http://localhost:8003/products
curl http://localhost:8003/products/1
```

Actualizar y eliminar un producto:
```bash
curl -X PUT http://localhost:8003/products/1 \
  -H "Content-Type: application/json" \
  -d '{"price":79.99,"stock":12}'

curl -X DELETE http://localhost:8003/products/1
```

# Arquitectura de Microservicios Multilenguaje (Local SQLite + AWS ECS Fargate & DynamoDB)

Arquitectura de cuatro microservicios independientes en Python, Java, Go y JavaScript. En entorno local funciona con **Docker Compose + SQLite** (4 volúmenes independientes) y en la nube funciona sobre **Amazon ECR + Amazon ECS con AWS Fargate + Amazon DynamoDB** cambiando únicamente variables de entorno (`DB_TYPE=sqlite` vs `DB_TYPE=dynamodb`), sin mantener dos versiones distintas del código.

## Arquitectura y Servicios

| Servicio | Lenguaje | Puerto | Base de datos Local (`DB_TYPE=sqlite`) | Base de datos AWS (`DB_TYPE=dynamodb`) |
| :--- | :--- | :---: | :--- | :--- |
| `users-api` | Python 3.12 (FastAPI + Boto3) | `8000` | `/data/users.db` (volumen `users_data`) | Tabla `users_table` (PK `id` String) |
| `auth-api` | Java 21 (HttpServer + AWS SDK v2) | `8001` | `/data/auth.db` (volumen `auth_data`) | Tabla `auth_table` (PK `id` String) |
| `orders-api` | Go 1.23 (`net/http` + AWS SDK v2) | `8002` | `/data/orders.db` (volumen `orders_data`) | Tabla `orders_table` (PK `id` String) |
| `products-api` | JavaScript (Node 22 + Express + AWS SDK v3) | `8003` | `/data/products.db` (volumen `products_data`) | Tabla `products_table` (PK `id` String) |
| `frontend` *(solo pruebas locales)* | HTML/JS (Nginx) | `8080` | No usa BD | No es necesario desplegarlo en Fargate |

### Variables de entorno soportadas por todas las APIs
- `DB_TYPE`: `sqlite` (por defecto en local) o `dynamodb` (en AWS Fargate).
- `DB_PATH`: ruta al archivo `.db` cuando `DB_TYPE=sqlite`.
- `DYNAMODB_TABLE`: nombre de la tabla DynamoDB cuando `DB_TYPE=dynamodb`.
- `AWS_REGION`: región de AWS (ej. `us-east-1`).
- `HOST` / `PORT`: por defecto `0.0.0.0` y el puerto asignado (`8000`–`8003`).

---

## Estructura del Repositorio

```text
.
├── docker-compose.yml
├── README.md
├── aws/
│   ├── iam/
│   │   └── ecs-dynamodb-policy.json
│   └── ecs-task-definitions/
│       ├── users-api-task.json
│       ├── auth-api-task.json
│       ├── orders-api-task.json
│       └── products-api-task.json
├── users-api/
├── auth-api/
├── orders-api/
├── products-api/
└── frontend/
```

---

## Parte 1: Ejecución Local (Docker Compose + SQLite)

```bash
git clone https://github.com/Kakozzz/Microservices.git
cd Microservices
docker compose up -d --build
docker compose ps
```

- Panel web local: `http://localhost:8080`
- Probar persistencia local:
  ```bash
  docker compose down
  docker compose up -d
  ```

---

## Parte 2–5: Despliegue en AWS (ECR + DynamoDB + ECS Fargate) al menor costo posible

Para mantener el costo en AWS al mínimo (casi **$0** si se apaga/elimina al terminar la demo):
- Se usa **Amazon DynamoDB** (capa gratuita permanente: 25 GB y 25 WCU/RCU, o bajo demanda ~$0.00 en pruebas). Evita el costo por hora y de IP pública de RDS.
- Se usa el tamaño mínimo de **AWS Fargate** (`0.25 vCPU` y `512 MB RAM` por tarea) y **sin Application Load Balancer ni NAT Gateway**, accediendo directo por la IP pública temporal de cada tarea (~$0.07/hora en total mientras los 4 servicios estén corriendo).
- Las imágenes multi-stage ocupan menos de 500 MB en total (dentro de la capa gratuita de ECR).

### Paso 1: Crear las 4 tablas en Amazon DynamoDB
En la consola de **DynamoDB → Tables → Create table**, crea 4 tablas independientes (todas con **Partition key: `id`** tipo **`String`**, y capacidad *On-demand* o *Provisioned Free Tier*):
1. `users_table`
2. `auth_table`
3. `orders_table`
4. `products_table`

O por AWS CLI (`us-east-1`):
```bash
for tbl in users_table auth_table orders_table products_table; do
  aws dynamodb create-table \
    --table-name $tbl \
    --attribute-definitions AttributeName=id,AttributeType=S \
    --key-schema AttributeName=id,KeyType=HASH \
    --billing-mode PAY_PER_REQUEST \
    --region us-east-1
done
```

### Paso 2: Crear repositorios en Amazon ECR y subir las 4 imágenes
Reemplaza `<AWS_ACCOUNT_ID>` y `<AWS_REGION>` (ej. `us-east-1`):

```bash
export AWS_REGION=us-east-1
export AWS_ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)

# 1. Crear los 4 repositorios ECR
for svc in users-api auth-api orders-api products-api; do
  aws ecr create-repository --repository-name $svc --region $AWS_REGION
done

# 2. Autenticar Docker con ECR
aws ecr get-login-password --region $AWS_REGION | \
  docker login --username AWS --password-stdin $AWS_ACCOUNT_ID.dkr.ecr.$AWS_REGION.amazonaws.com

# 3. Construir, etiquetar y subir (si usas Fargate x86_64)
for svc in users-api auth-api orders-api products-api; do
  docker build --platform linux/amd64 -t $svc:latest ./$svc
  docker tag $svc:latest $AWS_ACCOUNT_ID.dkr.ecr.$AWS_REGION.amazonaws.com/$svc:latest
  docker push $AWS_ACCOUNT_ID.dkr.ecr.$AWS_REGION.amazonaws.com/$svc:latest
done
```

### Paso 3: Configurar permisos IAM para ECS Fargate
- **Task Execution Role (`ecsTaskExecutionRole`):** permite a Fargate descargar imágenes de ECR y enviar logs a CloudWatch (`AmazonECSTaskExecutionRolePolicy`).
- **Task Role (`ecsMicroservicesTaskRole`):** permite a los contenedores leer/escribir en las 4 tablas de DynamoDB usando la política de mínimo privilegio en [ecs-dynamodb-policy.json](aws/iam/ecs-dynamodb-policy.json). *(Si usas AWS Academy Learner Lab, puedes usar directamente `LabRole` en ambos campos).*

### Paso 4: Crear Clúster ECS, Security Group y los 4 Servicios en Fargate
1. En **ECS → Clusters → Create cluster**, crea el clúster `microservices-cluster` con **AWS Fargate (serverless)**.
2. En **EC2 → Security Groups**, crea un Security Group (`ecs-microservices-sg`) con reglas de entrada (**Inbound rules**) para TCP `8000`, `8001`, `8002` y `8003` desde `0.0.0.0/0` (o tu IP).
3. En **ECS → Task Definitions**, registra las 4 definiciones de tarea usando las plantillas en `aws/ecs-task-definitions/` (reemplazando `<AWS_ACCOUNT_ID>` y `<AWS_REGION>`).
4. En el clúster `microservices-cluster`, crea **4 servicios independientes** (`Launch type: FARGATE`, `Desired tasks: 1`, en la VPC por defecto, subredes públicas, **Auto-assign public IP: ENABLED**, y el Security Group `ecs-microservices-sg`).
5. Anota la **Public IP** asignada a la tarea en ejecución de cada servicio (`ECS → Cluster → Service → Tasks → Network → Public IP`).

---

## Pruebas de Endpoints (Local y AWS)

Sustituye `<HOST>` por `localhost` en pruebas locales, o por la **Public IP de cada tarea Fargate** en AWS:

```bash
# 1. Users API (:8000)
curl http://<HOST_USERS>:8000/health
curl -X POST http://<HOST_USERS>:8000/users -H "Content-Type: application/json" \
  -d '{"name":"Ana Perez","email":"ana@correo.com","password":"secret123","role":"admin"}'
curl http://<HOST_USERS>:8000/users

# 2. Auth API (:8001) - Credenciales seed: mc / admin123
curl http://<HOST_AUTH>:8001/auth/status
curl -X POST http://<HOST_AUTH>:8001/auth/login -H "Content-Type: application/json" \
  -d '{"username":"mc","password":"admin123"}'
curl http://<HOST_AUTH>:8001/auth/logs

# 3. Orders API (:8002)
curl -X POST http://<HOST_ORDERS>:8002/orders -H "Content-Type: application/json" \
  -d '{"user_id":1,"product_id":1,"quantity":2,"total":199.98,"status":"pending"}'
curl -X PATCH http://<HOST_ORDERS>:8002/orders/1/status -H "Content-Type: application/json" \
  -d '{"status":"shipped"}'
curl http://<HOST_ORDERS>:8002/orders

# 4. Products API (:8003)
curl -X POST http://<HOST_PRODUCTS>:8003/products -H "Content-Type: application/json" \
  -d '{"name":"Teclado Mecanico","description":"Switch rojo","price":85.50,"stock":15}'
curl http://<HOST_PRODUCTS>:8003/products
```

### Verificar persistencia en Fargate y Logs en CloudWatch
1. En **ECS → Service → Tasks**, selecciona la tarea en ejecución y presiona **Stop task**. Fargate creará una tarea nueva automáticamente; consulta el endpoint `GET` con la nueva IP pública (o revisa **DynamoDB → Explore table items**) para confirmar que los datos siguen intactos.
2. En **CloudWatch → Log groups**, abre `/ecs/users-api`, `/ecs/auth-api`, `/ecs/orders-api` y `/ecs/products-api` para ver los logs de ejecución de cada contenedor.

---

## Limpieza en AWS al finalizar (para evitar cobros)
1. En **ECS**, actualiza los 4 servicios a `0` tareas (o elimínalos) y elimina el clúster `microservices-cluster`.
2. En **ECR**, elimina los 4 repositorios (`users-api`, `auth-api`, `orders-api`, `products-api`).
3. En **DynamoDB**, elimina las 4 tablas (`users_table`, `auth_table`, `orders_table`, `products_table`).
4. En **CloudWatch → Log groups**, elimina los grupos `/ecs/*` si ya no los necesitas.

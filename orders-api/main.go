package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/credentials"
	"github.com/aws/aws-sdk-go-v2/feature/dynamodb/attributevalue"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
	_ "modernc.org/sqlite"
)

type Order struct {
	ID        int64   `json:"id"`
	UserID    int64   `json:"user_id"`
	ProductID int64   `json:"product_id"`
	Quantity  int     `json:"quantity"`
	Total     float64 `json:"total"`
	Status    string  `json:"status"`
	CreatedAt string  `json:"created_at"`
	UpdatedAt string  `json:"updated_at"`
}

type dynamoOrderItem struct {
	ID        string  `dynamodbav:"id"`
	UserID    int64   `dynamodbav:"user_id"`
	ProductID int64   `dynamodbav:"product_id"`
	Quantity  int     `dynamodbav:"quantity"`
	Total     float64 `dynamodbav:"total"`
	Status    string  `dynamodbav:"status"`
	CreatedAt string  `dynamodbav:"created_at"`
	UpdatedAt string  `dynamodbav:"updated_at"`
}

type OrderCreateRequest struct {
	UserID    int64   `json:"user_id"`
	ProductID int64   `json:"product_id"`
	Quantity  int     `json:"quantity"`
	Total     float64 `json:"total"`
	Status    string  `json:"status"`
}

type OrderUpdateRequest struct {
	UserID    *int64   `json:"user_id"`
	ProductID *int64   `json:"product_id"`
	Quantity  *int     `json:"quantity"`
	Total     *float64 `json:"total"`
	Status    *string  `json:"status"`
}

type StatusUpdateRequest struct {
	Status string `json:"status"`
}

var validStatuses = map[string]bool{
	"pending":   true,
	"confirmed": true,
	"shipped":   true,
	"delivered": true,
	"cancelled": true,
}

var (
	db             *sql.DB
	dbType         string
	dbPath         string
	dynamoClient   *dynamodb.Client
	dynamoTable    string
	awsRegion      string
	dynamoEndpoint string
)

func env(key, fallback string) string {
	val := strings.TrimSpace(os.Getenv(key))
	if val == "" {
		return fallback
	}
	return val
}

func isDynamo() bool {
	return dbType == "dynamodb"
}

func nowUTC() string {
	return time.Now().UTC().Format("2006-01-02 15:04:05")
}

func initDB() error {
	if isDynamo() {
		ctx := context.Background()
		opts := []func(*config.LoadOptions) error{
			config.WithRegion(awsRegion),
		}
		if dynamoEndpoint != "" {
			accessKey := env("AWS_ACCESS_KEY_ID", "local")
			secretKey := env("AWS_SECRET_ACCESS_KEY", "local")
			opts = append(opts, config.WithCredentialsProvider(credentials.NewStaticCredentialsProvider(accessKey, secretKey, "")))
		}
		cfg, err := config.LoadDefaultConfig(ctx, opts...)
		if err != nil {
			return err
		}
		dynamoClient = dynamodb.NewFromConfig(cfg, func(o *dynamodb.Options) {
			if dynamoEndpoint != "" {
				o.BaseEndpoint = aws.String(dynamoEndpoint)
			}
		})
		return nil
	}

	dir := filepath.Dir(dbPath)
	if dir != "" && dir != "." {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return err
		}
	}

	var err error
	db, err = sql.Open("sqlite", dbPath)
	if err != nil {
		return err
	}
	db.SetMaxOpenConns(1)

	if _, err := db.Exec(`PRAGMA journal_mode=WAL;`); err != nil {
		return err
	}

	_, err = db.Exec(`
		CREATE TABLE IF NOT EXISTS orders (
			id INTEGER PRIMARY KEY AUTOINCREMENT,
			user_id INTEGER NOT NULL,
			product_id INTEGER NOT NULL,
			quantity INTEGER NOT NULL,
			total REAL NOT NULL,
			status TEXT NOT NULL DEFAULT 'pending',
			created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
			updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
		)
	`)
	return err
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func parseID(r *http.Request) (int64, error) {
	raw := r.PathValue("id")
	id, err := strconv.ParseInt(raw, 10, 64)
	if err != nil || id <= 0 {
		return 0, errors.New("invalid order id")
	}
	return id, nil
}

func dynamoNextID(ctx context.Context) (int64, error) {
	resp, err := dynamoClient.UpdateItem(ctx, &dynamodb.UpdateItemInput{
		TableName: aws.String(dynamoTable),
		Key: map[string]types.AttributeValue{
			"id": &types.AttributeValueMemberS{Value: "__counter__"},
		},
		UpdateExpression: aws.String("ADD seq :inc"),
		ExpressionAttributeValues: map[string]types.AttributeValue{
			":inc": &types.AttributeValueMemberN{Value: "1"},
		},
		ReturnValues: types.ReturnValueUpdatedNew,
	})
	if err != nil {
		return 0, err
	}
	seqAttr, ok := resp.Attributes["seq"].(*types.AttributeValueMemberN)
	if !ok {
		return 0, errors.New("failed to read counter attribute")
	}
	return strconv.ParseInt(seqAttr.Value, 10, 64)
}

func dynamoItemToOrder(item dynamoOrderItem) (Order, error) {
	id, err := strconv.ParseInt(item.ID, 10, 64)
	if err != nil {
		return Order{}, err
	}
	return Order{
		ID:        id,
		UserID:    item.UserID,
		ProductID: item.ProductID,
		Quantity:  item.Quantity,
		Total:     item.Total,
		Status:    item.Status,
		CreatedAt: item.CreatedAt,
		UpdatedAt: item.UpdatedAt,
	}, nil
}

func getOrderByID(ctx context.Context, id int64) (*Order, error) {
	if isDynamo() {
		resp, err := dynamoClient.GetItem(ctx, &dynamodb.GetItemInput{
			TableName: aws.String(dynamoTable),
			Key: map[string]types.AttributeValue{
				"id": &types.AttributeValueMemberS{Value: strconv.FormatInt(id, 10)},
			},
		})
		if err != nil {
			return nil, err
		}
		if len(resp.Item) == 0 {
			return nil, sql.ErrNoRows
		}
		var item dynamoOrderItem
		if err := attributevalue.UnmarshalMap(resp.Item, &item); err != nil {
			return nil, err
		}
		o, err := dynamoItemToOrder(item)
		if err != nil {
			return nil, err
		}
		return &o, nil
	}

	var o Order
	err := db.QueryRow(
		`SELECT id, user_id, product_id, quantity, total, status, created_at, updated_at FROM orders WHERE id = ?`,
		id,
	).Scan(&o.ID, &o.UserID, &o.ProductID, &o.Quantity, &o.Total, &o.Status, &o.CreatedAt, &o.UpdatedAt)
	if err != nil {
		return nil, err
	}
	return &o, nil
}

func handleHealth(w http.ResponseWriter, r *http.Request) {
	resp := map[string]any{
		"status":  "ok",
		"service": "orders-api",
		"db_type": dbType,
	}
	if isDynamo() {
		resp["table"] = dynamoTable
		resp["region"] = awsRegion
	} else {
		resp["db_path"] = dbPath
	}
	writeJSON(w, http.StatusOK, resp)
}

func handleListOrders(w http.ResponseWriter, r *http.Request) {
	if isDynamo() {
		orders := make([]Order, 0)
		var lastKey map[string]types.AttributeValue
		for {
			resp, err := dynamoClient.Scan(r.Context(), &dynamodb.ScanInput{
				TableName:         aws.String(dynamoTable),
				ExclusiveStartKey: lastKey,
			})
			if err != nil {
				writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
				return
			}
			for _, raw := range resp.Items {
				var item dynamoOrderItem
				if err := attributevalue.UnmarshalMap(raw, &item); err != nil {
					continue
				}
				if item.ID == "__counter__" {
					continue
				}
				if o, err := dynamoItemToOrder(item); err == nil {
					orders = append(orders, o)
				}
			}
			if len(resp.LastEvaluatedKey) == 0 {
				break
			}
			lastKey = resp.LastEvaluatedKey
		}
		sort.Slice(orders, func(i, j int) bool { return orders[i].ID < orders[j].ID })
		writeJSON(w, http.StatusOK, map[string]any{
			"orders": orders,
			"count":  len(orders),
		})
		return
	}

	rows, err := db.Query(
		`SELECT id, user_id, product_id, quantity, total, status, created_at, updated_at FROM orders ORDER BY id ASC`,
	)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	defer rows.Close()

	orders := make([]Order, 0)
	for rows.Next() {
		var o Order
		if err := rows.Scan(&o.ID, &o.UserID, &o.ProductID, &o.Quantity, &o.Total, &o.Status, &o.CreatedAt, &o.UpdatedAt); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		orders = append(orders, o)
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"orders": orders,
		"count":  len(orders),
	})
}

func handleGetOrder(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	order, err := getOrderByID(r.Context(), id)
	if errors.Is(err, sql.ErrNoRows) {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "Order not found"})
		return
	}
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, order)
}

func handleCreateOrder(w http.ResponseWriter, r *http.Request) {
	var req OrderCreateRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid JSON payload"})
		return
	}
	if req.UserID <= 0 || req.ProductID <= 0 || req.Quantity <= 0 || req.Total < 0 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "user_id, product_id, quantity must be > 0 and total >= 0"})
		return
	}
	status := strings.ToLower(strings.TrimSpace(req.Status))
	if status == "" {
		status = "pending"
	}
	if !validStatuses[status] {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid status. Allowed: pending, confirmed, shipped, delivered, cancelled"})
		return
	}

	if isDynamo() {
		id, err := dynamoNextID(r.Context())
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		now := nowUTC()
		item := dynamoOrderItem{
			ID:        strconv.FormatInt(id, 10),
			UserID:    req.UserID,
			ProductID: req.ProductID,
			Quantity:  req.Quantity,
			Total:     req.Total,
			Status:    status,
			CreatedAt: now,
			UpdatedAt: now,
		}
		av, err := attributevalue.MarshalMap(item)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		if _, err := dynamoClient.PutItem(r.Context(), &dynamodb.PutItemInput{
			TableName: aws.String(dynamoTable),
			Item:      av,
		}); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		order, _ := dynamoItemToOrder(item)
		writeJSON(w, http.StatusCreated, order)
		return
	}

	res, err := db.Exec(
		`INSERT INTO orders (user_id, product_id, quantity, total, status) VALUES (?, ?, ?, ?, ?)`,
		req.UserID, req.ProductID, req.Quantity, req.Total, status,
	)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	id, _ := res.LastInsertId()
	order, err := getOrderByID(r.Context(), id)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusCreated, order)
}

func handleUpdateOrder(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	existing, err := getOrderByID(r.Context(), id)
	if errors.Is(err, sql.ErrNoRows) {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "Order not found"})
		return
	}
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}

	var req OrderUpdateRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid JSON payload"})
		return
	}

	userID := existing.UserID
	productID := existing.ProductID
	quantity := existing.Quantity
	total := existing.Total
	status := existing.Status

	if req.UserID != nil {
		if *req.UserID <= 0 {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "user_id must be > 0"})
			return
		}
		userID = *req.UserID
	}
	if req.ProductID != nil {
		if *req.ProductID <= 0 {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "product_id must be > 0"})
			return
		}
		productID = *req.ProductID
	}
	if req.Quantity != nil {
		if *req.Quantity <= 0 {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "quantity must be > 0"})
			return
		}
		quantity = *req.Quantity
	}
	if req.Total != nil {
		if *req.Total < 0 {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "total must be >= 0"})
			return
		}
		total = *req.Total
	}
	if req.Status != nil {
		s := strings.ToLower(strings.TrimSpace(*req.Status))
		if !validStatuses[s] {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid status. Allowed: pending, confirmed, shipped, delivered, cancelled"})
			return
		}
		status = s
	}

	if isDynamo() {
		now := nowUTC()
		item := dynamoOrderItem{
			ID:        strconv.FormatInt(id, 10),
			UserID:    userID,
			ProductID: productID,
			Quantity:  quantity,
			Total:     total,
			Status:    status,
			CreatedAt: existing.CreatedAt,
			UpdatedAt: now,
		}
		av, err := attributevalue.MarshalMap(item)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		if _, err := dynamoClient.PutItem(r.Context(), &dynamodb.PutItemInput{
			TableName: aws.String(dynamoTable),
			Item:      av,
		}); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		updated, _ := dynamoItemToOrder(item)
		writeJSON(w, http.StatusOK, updated)
		return
	}

	_, err = db.Exec(
		`UPDATE orders SET user_id = ?, product_id = ?, quantity = ?, total = ?, status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?`,
		userID, productID, quantity, total, status, id,
	)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	updated, _ := getOrderByID(r.Context(), id)
	writeJSON(w, http.StatusOK, updated)
}

func handleUpdateStatus(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	var req StatusUpdateRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid JSON payload"})
		return
	}
	status := strings.ToLower(strings.TrimSpace(req.Status))
	if !validStatuses[status] {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid status. Allowed: pending, confirmed, shipped, delivered, cancelled"})
		return
	}

	if isDynamo() {
		now := nowUTC()
		resp, err := dynamoClient.UpdateItem(r.Context(), &dynamodb.UpdateItemInput{
			TableName: aws.String(dynamoTable),
			Key: map[string]types.AttributeValue{
				"id": &types.AttributeValueMemberS{Value: strconv.FormatInt(id, 10)},
			},
			ConditionExpression: aws.String("attribute_exists(id)"),
			UpdateExpression:    aws.String("SET #st = :st, updated_at = :upd"),
			ExpressionAttributeNames: map[string]string{
				"#st": "status",
			},
			ExpressionAttributeValues: map[string]types.AttributeValue{
				":st":  &types.AttributeValueMemberS{Value: status},
				":upd": &types.AttributeValueMemberS{Value: now},
			},
			ReturnValues: types.ReturnValueAllNew,
		})
		if err != nil {
			var condErr *types.ConditionalCheckFailedException
			if errors.As(err, &condErr) {
				writeJSON(w, http.StatusNotFound, map[string]string{"error": "Order not found"})
				return
			}
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		var item dynamoOrderItem
		if err := attributevalue.UnmarshalMap(resp.Attributes, &item); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		updated, _ := dynamoItemToOrder(item)
		writeJSON(w, http.StatusOK, updated)
		return
	}

	res, err := db.Exec(
		`UPDATE orders SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?`,
		status, id,
	)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	affected, _ := res.RowsAffected()
	if affected == 0 {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "Order not found"})
		return
	}
	updated, _ := getOrderByID(r.Context(), id)
	writeJSON(w, http.StatusOK, updated)
}

func handleDeleteOrder(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}

	if isDynamo() {
		resp, err := dynamoClient.DeleteItem(r.Context(), &dynamodb.DeleteItemInput{
			TableName: aws.String(dynamoTable),
			Key: map[string]types.AttributeValue{
				"id": &types.AttributeValueMemberS{Value: strconv.FormatInt(id, 10)},
			},
			ReturnValues: types.ReturnValueAllOld,
		})
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		if len(resp.Attributes) == 0 {
			writeJSON(w, http.StatusNotFound, map[string]string{"error": "Order not found"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"deleted": true, "id": id})
		return
	}

	res, err := db.Exec(`DELETE FROM orders WHERE id = ?`, id)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	affected, _ := res.RowsAffected()
	if affected == 0 {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "Order not found"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true, "id": id})
}

func withCORS(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS")
		w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func main() {
	host := env("HOST", "0.0.0.0")
	port := env("PORT", "8002")
	dbType = strings.ToLower(env("DB_TYPE", "sqlite"))
	dbPath = env("DB_PATH", "/data/orders.db")
	dynamoTable = env("DYNAMODB_TABLE", "orders_table")
	awsRegion = env("AWS_REGION", env("AWS_DEFAULT_REGION", "us-east-1"))
	dynamoEndpoint = env("DYNAMODB_ENDPOINT", "")

	if err := initDB(); err != nil {
		log.Fatalf("failed to initialize database: %v", err)
	}
	if db != nil {
		defer db.Close()
	}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", handleHealth)
	mux.HandleFunc("GET /orders", handleListOrders)
	mux.HandleFunc("GET /orders/{id}", handleGetOrder)
	mux.HandleFunc("POST /orders", handleCreateOrder)
	mux.HandleFunc("PUT /orders/{id}", handleUpdateOrder)
	mux.HandleFunc("PATCH /orders/{id}/status", handleUpdateStatus)
	mux.HandleFunc("DELETE /orders/{id}", handleDeleteOrder)

	addr := fmt.Sprintf("%s:%s", host, port)
	target := dbPath
	if isDynamo() {
		target = "dynamodb:" + dynamoTable
	}
	log.Printf("orders-api listening on http://%s (%s)", addr, target)
	if err := http.ListenAndServe(addr, withCORS(mux)); err != nil {
		log.Fatalf("server error: %v", err)
	}
}

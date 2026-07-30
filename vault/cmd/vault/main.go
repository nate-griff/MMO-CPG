package main

import (
	"log"
	"net/http"

	"github.com/nate-griff/MMO-CPG/vault/internal/api"
)

func main() {
	router := api.NewRouter(api.Dependencies{})
	log.Println("listening on :8080")
	if err := http.ListenAndServe(":8080", router); err != nil {
		log.Fatal(err)
	}
}

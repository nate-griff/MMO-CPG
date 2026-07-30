package main

import (
	"log"
	"net/http"

	"github.com/nate-griff/MMO-CPG/vault/internal/api"
	"github.com/nate-griff/MMO-CPG/vault/web"
)

func main() {
	router := api.NewRouter(api.Dependencies{
		StaticHandler: api.NewStaticHandler(web.FS),
	})
	log.Println("listening on :8080")
	if err := http.ListenAndServe(":8080", router); err != nil {
		log.Fatal(err)
	}
}

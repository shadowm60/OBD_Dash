#ifndef _I2C_H_
#define _I2C_H_

#include "esp_log.h"
#include "esp_err.h"
#include "driver/gpio.h"
#include "hal/i2c_types.h"
#include "sdkconfig.h"
#include "driver/i2c_master.h"

#define I2C_MASTER_SCL_IO           CONFIG_I2C_MASTER_SCL //9       /*!< GPIO number used for I2C master clock */
#define I2C_MASTER_SDA_IO           CONFIG_I2C_MASTER_SDA //8       /*!< GPIO number used for I2C master data  */
#define I2C_MASTER_NUM              0       /*!< I2C master i2c port number, the number of i2c peripheral interfaces available will depend on the chip */
#define I2C_MASTER_FREQ_HZ          400000                     /*!< I2C master clock frequency */
#define I2C_MASTER_TIMEOUT_MS       1000

#define CH422G_MAX_PINS 8

typedef enum {
    CH422G_IN = 0,
    CH422G_OUT = 1
} ch422g_pin_dir_t;

typedef struct {
    i2c_port_t i2c_port;
    uint8_t i2c_addr;
    ch422g_pin_dir_t pin_dir[CH422G_MAX_PINS];
} ch422g_config_t;

esp_err_t ch422g_init(const ch422g_config_t *cfg);
esp_err_t ch422g_write_pin(uint8_t pin, uint8_t level);
esp_err_t ch422g_read_pin(uint8_t pin, uint8_t *level);

/* Pin levels of IO0..7 (bit n = EXIOn), see i2c_io.c for how. On this board:
 * bit 0 = DI0, bit 5 = DI1 (low = input active, the optocoupler conducts). */
esp_err_t ch422g_read_io(uint8_t *levels);   /* ESP_ERR_NOT_SUPPORTED on the 7 inch board */

/* OC0..3 output register (bit n = OCn, 1 = high). On this board OC0 / OC1
 * drive DO0 / DO1 through optocouplers: low = output on. */
esp_err_t ch422g_write_oc(uint8_t bits);     /* ESP_ERR_NOT_SUPPORTED on the 7 inch board */

/* Board features (Kconfig "Board"). The 7 inch board has no DI/DO (IO0, IO7,
 * OC0-3 not connected), no RTC, and its EXIO5 is the USB / CAN switch. */
#if CONFIG_OBD_BOARD_LCD7
#define BOARD_NAME      "ESP32-S3-Touch-LCD-7"
#define BOARD_HAS_DIO   0
#define BOARD_HAS_RTC   0
#else
#define BOARD_NAME      "ESP32-S3-Touch-LCD-5"
#define BOARD_HAS_DIO   1
#define BOARD_HAS_RTC   1
#endif

/* 7 inch board: GPIO19/20 go to native USB (false) or to the CAN transceiver
 * (true), via CH422G EXIO5. Call with true before starting TWAI; the native USB
 * port stops working until it is switched back or the board is power cycled.
 * No-op (ESP_OK) on the 5 inch board. */
esp_err_t board_select_can(bool can);


void i2c_io_init(void);

/* The shared I2C bus (CH422G, GT911 touch, PCF85063 RTC and the terminal's
 * SDA/SCL), NULL before i2c_io_init(). Thread safe for transactions. */
i2c_master_bus_handle_t board_i2c_bus(void);
void waveshare_esp32_s3_touch_reset(void);
esp_err_t wavesahre_rgb_lcd_bl_on(void);
esp_err_t wavesahre_rgb_lcd_bl_off(void);
void sdcard_cs_low(void);
void sdcard_cs_high(void);

#endif